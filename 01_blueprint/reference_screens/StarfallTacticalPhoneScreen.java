package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.starfall.bridge.StarfallHoloNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * S21 Handheld Tactical Phone Screen (StarfallTacticalPhoneScreen).
 *
 * <p>Preserves public constructor (BlockPos pos, String json) and supports 3 CHIRAL-ECHO tabs:
 * 1. telemetry: Dynamic horde cap -> overflow stat/mutant buff pillars, mini radar, 3D Ping, 6 beacons
 * 2. airdrop: 34x34 Chiral Gold ItemStack Smart Airdrop 4-Pick
 * 3. tutorials: Built-in 8 T0-T5 Tutorial Cards (F3+T live reloadable)
 */
public final class StarfallTacticalPhoneScreen extends StarfallChiralBaseScreen {
    private static final String[] BEACON_KINDS = {
            "strafe", "white_phosphorus", "emp", "kinetic_lance", "mffs_overload", "combat_drones"
    };
    private static final String[] BEACON_LABELS = {
            "1. 機砲掃射", "2. 白磷彈幕", "3. EMP脈衝", "4. 動能長矛", "5. 護盾過載", "6. 支援機甲"
    };

    private record SmartDropSpec(String type, String itemId, String title, String subtitle, String legacyCmd) {
    }

    private static final SmartDropSpec[] SMART_DROPS = new SmartDropSpec[]{
            new SmartDropSpec("ammo", "minecraft:spectral_arrow", "[1] 智慧口徑彈藥空投",
                    "自動匹配主副手槍枝口徑・附破片手榴彈 (1鐵幣)", "bastion radial supply_ammo"),
            new SmartDropSpec("medical", "minecraft:golden_apple", "[2] 野戰醫療防彈空投",
                    "醫療包×4・無限耐久插板・金蘋果與抗性藥劑 (1鐵幣)", "bastion radial supply_medical"),
            new SmartDropSpec("materials", "minecraft:iron_ingot", "[3] 建材與戰略礦空投",
                    "鐵/銅/紅石・深板岩磚・Lv2+ 附鉑/鎳戰略礦 (1鐵幣)", "bastion radial supply_materials"),
            new SmartDropSpec("ordnance", "minecraft:tnt", "[4] 重裝爆破軍火空投",
                    "HE砲彈・RPG火箭彈・迫擊砲彈・反裝甲地雷 (1鐵幣)", "bastion radial supply_ordnance")
    };

    private static final List<StarfallUiContent.TutorialCard> FALLBACK_TUTORIALS = List.of(
            new StarfallUiContent.TutorialCard("t0", "T0 開局備戰", "1. 戰略沙盤部署與 V8-D 雙八角環",
                    "於 3×3 全息沙盤確認綠標礦哨與敵堡方位啟動戰役，透過雙戰術工具指揮全軍。",
                    "通訊終端 [按住R] | 維修槌 [按住R / Tab建牆] | ESC → ★ 星殞設定",
                    List.of("於 S02 戰略沙盤選取規模與難度，免費重骰後點擊確認開戰。",
                            "持通訊終端按住 R 開啟 V8-D 中空八角環：空投、3D標記、傳送與調度隨從。",
                            "白晝非交戰期可於 S01 指揮中樞鎖定時間整備，就緒後啟動夜戰。"),
                    "所有 CHIRAL-ECHO 面板皆零高斯模糊、不暫停戰局，保持視野清晰。"),
            new StarfallUiContent.TutorialCard("t1a", "T1 物理解耦", "2. 統一金庫與現場 12m 物理解耦升級",
                    "全隊共用基地統一金庫與 AE2 自動扣料池，走到哪棟建築旁就現場升級哪棟。",
                    "點擊左上 ECHO 3D 模型或左下開羅爾光柱直接觸發升級/搶修",
                    List.of("擊殺賞金與契約報酬全數匯入基地統一金庫，升級與採購自動扣款。",
                            "S01 指揮中樞僅升級中樞本體，點其他建築會射出 3D 光束指引你前往現場。",
                            "S11 四向防爆門走到哪門升哪門；外環 S12~S17 每座巨塔皆有專屬中文面板。"),
                    "防線受損保留 ECHO 點雲虛影，可於 S15 無人機雷達一鍵批次重建。"),
            new StarfallUiContent.TutorialCard("t1b", "T1 兵種救援", "3. 五大兵種背架、虛擬彈藥與倒地爬行",
                    "於 S04 軍械大樓切換五大兵種與免費配件，彈藥存入免佔格虛擬彈藥庫。",
                    "[F1] 智能補彈與插板 | [Z] 切瞄具 | [Shift+Z] 切槍口 | 倒地 [G] 求救",
                    List.of("切換突擊、工兵、醫護、重裝或偵察背架，免費裝卸紅點/ACOG與消音器。",
                            "重傷倒地可 WASD 爬行尋掩護，按 [G] 呼叫醫護兵，隊友可肩扛救援。",
                            "遭變異體撲咬抓起時立即按 [Shift] 掙脫自救。"),
                    "S05 八大採購軍官面板支援 Shift+左鍵 x5 批次列印物資。"),
            new StarfallUiContent.TutorialCard("t2a", "T2 四大專精", "4. 戰術走廊推進與前哨四大專精定案",
                    "沿公路奪回前哨擴張推進走廊，T2 起選定防禦砲座、野戰醫療、礦物開採或載具整備。",
                    "前哨終端 S18 [雙軌升階：純幣 / 半價幣+精煉鋼]",
                    List.of("雙軌升階：可用純統一金庫銅幣，或半價銅幣搭配精煉鋼/合金升階前哨。",
                            "沙盤綠色光柱為『■礦點哨站』，佔領並升級深鑽可產出戰略礦與精煉合金箱。",
                            "於 S02 沙盤將公路 Lv1→Lv3 拓寬，供重卡與護衛車隊高速雙向通行。"),
                    "利用工程八角環『全息支線』可從既有道路切線拖曳鋪設 80m 戰術支線。"),
            new StarfallUiContent.TutorialCard("t2b", "T2 陸運鐵律", "5. 精煉合金實體貨箱與武裝車隊押運",
                    "嚴禁野外量子隔空傳礦！礦哨貨箱須由玩家卡車或 NPC 武裝車隊陸運回 B1 月台。",
                    "S19 礦哨裝車 → 戰備公路押運 → S08 南向 9×5 月台一鍵卸貨",
                    List.of("於 S19 礦哨月台將『精煉合金貨箱』吊掛上卡車或雙手抱起（抱箱期間禁折躍）。",
                            "亦可派遣 NPC 武裝護衛車隊自動往返礦哨與主基地 B1 卸貨月台。",
                            "若車隊遇襲發出 120s SOS 警報，請立即馳援清怪或搶修斷橋。"),
                    "在公路要衝用 Tab 鋪設龍牙拒馬與 S20 哨戒砲塔可大幅降低車隊受阻率。"),
            new StarfallUiContent.TutorialCard("t3", "T3 屍潮天災", "6. 屍潮封頂轉超額強化與電網天災雙軌復電",
                    "同場屍潮達上限後轉為強化血量破障與特感倍率；電網天災採雙軌復電。",
                    "S07 彭羅斯電網 [軌道 A 撐秒自動復電 / 軌道 B 現場手動立即復電]",
                    List.of("動態屍潮封頂確保高幀率不卡頓，超額威脅轉化為殭屍素質與特感突變強化。",
                            "『電網天災』為純天災（不額外刷怪），會使 MFFS 護盾與自動砲塔暫時停擺。",
                            "軌道 A 撐過秒數自動復電（升電廠縮短秒數）；軌道 B 衝去 S07 手動合閘立即復電！"),
                    "牆頭預置手動重機槍與強化城門可在停電空窗期穩守防線。"),
            new StarfallUiContent.TutorialCard("t4", "T4 砲塔空投", "7. 34×34 哨戒砲塔選配與智慧口徑空投",
                    "右鍵哨戒砲塔直開 S20 選配無限供彈主砲並直點四根伺服光柱強化。",
                    "S20 哨戒砲塔 [0銅無損拆卸] | S21 智慧空投 4 選 1",
                    List.of("於 S20 透過 34×34 槍架為砲塔換裝 M249/RPK/SCAR-H/M95，點擊四光柱強化伺服。",
                            "擊殺特感取得鐵幣可隨時於本機『智慧空投』分頁呼叫 4 類補給箱（零雷擊）。",
                            "空載具永不自爆，可於 S06 機庫執行遠端無損拖吊回庫。"),
                    "空域封印僅停用定翼噴射戰機，T4 機庫仍可部署旋翼武裝直升機。"),
            new StarfallUiContent.TutorialCard("t5", "T5 終局搬遷", "8. 雙層力場攻堅、核平終局與異地熱搬遷",
                    "打通敵主堡前哨鏈路並擊破 4 座內城護盾塔，以強襲斬首或洲際核飛彈獲勝。",
                    "S16 軌道巨砲狙擊護盾塔 → S12 T3 導彈井發射 Path B 洲際核飛彈",
                    List.of("外層力場：奪取連通至敵方主堡的公路前哨鏈路解除外盾。",
                            "內層力場：親征或用 S16 軌道巨砲遠距轟毀 4 座內城護盾雷射塔。",
                            "通關後於 S23 勝利結算可選『無盡血月極限防衛』或『異地熱搬遷 +3600m』！"),
                    "ESC 星殞設定左下雙音量光柱可直接點擊以 +20% 步進獨立調整語音與戰鬥音量。")
    );

    private static final Map<String, ItemStack> ICON_CACHE = new HashMap<>();

    private int hordeActive = 0;
    private int hordeCap = 60;
    private int hordeOverflowPct = 0;
    private int powerLv = 1;
    private int tutorialIdx = 0;

    public StarfallTacticalPhoneScreen(BlockPos pos, String json) {
        super("S21", "tactical_phone", Component.literal("單兵戰術手機 — 屍潮超額遙測・智慧空投・教學手冊"), pos, -1, json);
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        if (tel != null) {
            this.powerLv = Math.max(1, tel.powerLv());
        }
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("tab") && !obj.get("tab").isJsonNull()) {
                String t = obj.get("tab").getAsString().trim().toLowerCase();
                if ("airdrop".equals(t)) this.activeTabIndex = 1;
                else if ("tutorials".equals(t) || "guide".equals(t)) this.activeTabIndex = 2;
                else this.activeTabIndex = 0;
            }
            if (obj.has("hordeActive")) hordeActive = Math.max(0, obj.get("hordeActive").getAsInt());
            if (obj.has("hordeCap")) hordeCap = Math.max(20, obj.get("hordeCap").getAsInt());
            if (obj.has("hordeOverflowPct")) hordeOverflowPct = Math.max(0, obj.get("hordeOverflowPct").getAsInt());
            if (obj.has("powerLv")) powerLv = Math.max(1, obj.get("powerLv").getAsInt());
        } catch (Throwable ignored) {
        }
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

    private List<StarfallUiContent.TutorialCard> activeTutorialList() {
        List<StarfallUiContent.TutorialCard> loaded = StarfallUiContent.getTutorials();
        return (loaded != null && !loaded.isEmpty()) ? loaded : FALLBACK_TUTORIALS;
    }

    @Override
    protected List<StrandTabSpec> buildTabs() {
        return List.of(
                new StrandTabSpec("telemetry", "1. 戰情與信標", StarfallCelesTheme.CYAN_INFO),
                new StrandTabSpec("airdrop", "2. 智慧空投4選1", StarfallCelesTheme.ACCENT),
                new StrandTabSpec("tutorials", "3. 戰術手冊8卡", StarfallCelesTheme.GREEN)
        );
    }

    @Override
    protected int fieldAccentColor() {
        return StarfallCelesTheme.CYAN_INFO;
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.DRONE;
    }

    @Override
    protected int echoModelTier() {
        return Math.max(1, Math.min(5, powerLv));
    }

    @Override
    protected String echoTopCaption() {
        return "ECHO // 戰術通訊衛星鏈路";
    }

    @Override
    protected String echoPrimaryActionId() {
        return "emit_3d_ping";
    }

    @Override
    protected String echoHoverHint() {
        return "直點 3D 衛星無人機：朝準星位置投射全隊 3D 戰術光標 (Ping)";
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        boolean blackout = tel != null && tel.powerBlackout();
        if (tel != null) {
            powerLv = Math.max(1, tel.powerLv());
            if (hordeActive == 0) {
                hordeActive = tel.bloodMoonActive() ? hordeCap : (tel.isNight() ? Math.round(hordeCap * 0.65F) : 12);
            }
            if (hordeOverflowPct == 0 && tel.bloodMoonActive()) {
                hordeOverflowPct = Math.max(25, tel.day() * 5);
            }
        }
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(3);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "活躍屍潮",
                hordeActive + "/" + hordeCap,
                Math.max(0.18F, Math.min(1.0F, (float) hordeActive / Math.max(1, hordeCap))),
                StarfallCelesTheme.ACCENT_2,
                "▲",
                "sim_horde_overflow",
                "{\"query\":\"horde_cap\"}",
                "直點光柱：檢視動態屍潮同場封頂上限（達上限不卡頓，超額轉化強化倍率）"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "溢出強化",
                "+" + hordeOverflowPct + "%",
                Math.max(0.15F, Math.min(1.0F, hordeOverflowPct / 120.0F)),
                hordeOverflowPct > 0 ? StarfallCelesTheme.RED : StarfallCelesTheme.GREEN,
                "▲",
                "sim_horde_overflow",
                "{\"query\":\"overflow_buff\"}",
                "直點光柱：檢視超額屍潮轉化之殭屍血量／破障／特感突變強化倍率"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "電網狀態",
                blackout ? "天災!" : ("Lv" + powerLv),
                blackout ? 0.14F : Math.max(0.22F, powerLv / 5.0F),
                blackout ? StarfallCelesTheme.RED : StarfallCelesTheme.CYAN_INFO,
                "▶",
                "goto_S07_grid",
                "{\"target\":\"power_grid\"}",
                "直點光柱：同步 S07 彭羅斯電網狀態並投射電網方位指引光束"
        ));
        return list;
    }

    private void emitCrosshairPing() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        HitResult hit = mc.player.pick(128.0, 1.0F, false);
        Vec3 loc = hit != null && hit.getType() != HitResult.Type.MISS
                ? hit.getLocation()
                : mc.player.getEyePosition().add(mc.player.getLookAngle().scale(48.0));
        String kind = Screen.hasShiftDown() ? "danger" : "objective";
        PacketDistributor.sendToServer(new StarfallHoloNetwork.Ping3DPayload(
                "", loc.x, loc.y + 0.35, loc.z, kind, 240
        ));
    }

    @Override
    protected void sendTerminalAction(String actionId, String payloadJson) {
        if ("emit_3d_ping".equals(actionId)) {
            playUiClick(1.25F);
            emitCrosshairPing();
            this.onClose();
            return;
        }
        super.sendTerminalAction(actionId, payloadJson);
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int gap = 4;
        int halfW = (rw - gap) / 2;

        if (activeTabIndex == 1) {
            // Tab 1: 34x34 Chiral Gold ItemStack Smart Airdrop 4-Pick
            int y = ry + 16;
            int shelfH = 44;
            for (int i = 0; i < SMART_DROPS.length; i++) {
                final SmartDropSpec sp = SMART_DROPS[i];
                addShelfItem(
                        rx,
                        y + i * (shelfH + 4),
                        rw,
                        shelfH,
                        resolveIcon(sp.itemId()),
                        "1幣",
                        sp.title(),
                        sp.subtitle(),
                        false,
                        true,
                        () -> {
                            BlockPos p = Minecraft.getInstance().player != null
                                    ? Minecraft.getInstance().player.blockPosition() : terminalPos;
                            PacketDistributor.sendToServer(new StarfallHoloNetwork.TerminalActionPayload(
                                    "airdrop_picker", "dispatch", p, -1,
                                    "{\"supplyType\":\"" + sp.type() + "\",\"command\":\"" + sp.legacyCmd() + "\"}"
                            ));
                            this.onClose();
                        },
                        "點擊 34×34 空投架：立即於前方安全空地投遞 " + sp.title()
                );
            }
            return;
        }

        if (activeTabIndex == 2) {
            // Tab 2: 8 T0-T5 Tutorial Cards navigator
            List<StarfallUiContent.TutorialCard> cards = activeTutorialList();
            int total = Math.max(1, cards.size());
            if (tutorialIdx >= total) tutorialIdx = 0;
            int navY = ry + rh - 30;
            addStrandButton(rx, navY, halfW, 19, "◀ 上一張教學卡", StarfallCelesTheme.CYAN_INFO, total > 1,
                    () -> tutorialIdx = (tutorialIdx - 1 + total) % total,
                    "切換至上一章戰術指南");
            addStrandButton(rx + halfW + gap, navY, halfW, 19,
                    "下一張教學卡 (" + (tutorialIdx + 1) + "/" + total + ") ▶", StarfallCelesTheme.ACCENT, total > 1,
                    () -> tutorialIdx = (tutorialIdx + 1) % total,
                    "切換至下一章戰術指南（支援 F3+T 熱重載 JSON）");
            return;
        }

        // Tab 0: Telemetry, Mini Radar, 3D Crosshair Ping & 6 Commander Beacons
        int radarS = 86;
        int ctrlX = rx + radarS + 8;
        int ctrlW = Math.max(110, rw - radarS - 8);

        addStrandButton(ctrlX, ry + 2, ctrlW, 21, "⌖ 準星 3D 戰術標記 (Ping)", StarfallCelesTheme.ACCENT, true,
                () -> {
                    emitCrosshairPing();
                    this.onClose();
                },
                "朝準星注視座標投射全隊可見 3D 距離標記（按住 Shift 標記紅危目標）");

        addStrandButton(ctrlX, ry + 26, ctrlW, 20, "開啟 S03 戰區光束折躍地圖", StarfallCelesTheme.CYAN_INFO, true,
                () -> {
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(new StarfallTpMapScreen(terminalPos, rawPayloadJson));
                    }
                },
                "開啟全息戰區立體光束折躍地圖（抱箱期間禁運）");

        addStrandButton(ctrlX, ry + 49, ctrlW, 20, "開啟 S02 3×3 戰略沙盤雷達", StarfallCelesTheme.GREEN, true,
                () -> {
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(new StarfallSandTableScreen(terminalPos, rawPayloadJson));
                    }
                },
                "檢視等高線戰略沙盤、礦哨車隊與道路拓寬");

        addStrandButton(ctrlX, ry + 72, ctrlW, 18, "系統設定與小地圖面板 (S23)", StarfallCelesTheme.GRAY, true,
                () -> {
                    if (this.minecraft != null) {
                        this.minecraft.setScreen(new StarfallEscSettingsScreen(this, rawPayloadJson));
                    }
                },
                "開啟 S23 開羅爾系統設定（音量立體光柱、光影 LOD、小地圖鎖北與回饋）");

        // 6 Commander Beacons (2 columns x 3 rows below mini-radar)
        int bTop = ry + radarS + 20;
        for (int i = 0; i < BEACON_KINDS.length; i++) {
            final String kind = BEACON_KINDS[i];
            int col = i % 2;
            int row = i / 2;
            addStrandButton(
                    rx + col * (halfW + gap),
                    bTop + row * 24,
                    halfW,
                    21,
                    BEACON_LABELS[i],
                    i < 3 ? StarfallCelesTheme.ACCENT_2 : StarfallCelesTheme.CYAN_INFO,
                    true,
                    () -> {
                        sendTerminalAction("commander_beacon",
                                "{\"kind\":\"" + kind + "\",\"x\":" + terminalPos.getX()
                                        + ",\"y\":" + (terminalPos.getY() + 2)
                                        + ",\"z\":" + terminalPos.getZ() + "}");
                        this.onClose();
                    },
                    "投射指揮官戰術火力支援信標：" + BEACON_LABELS[i]
            );
        }
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        if (activeTabIndex == 1) {
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                    "智慧空投 4 選 1（消耗 1 鐵幣・自動偵測槍枝口徑・零雷擊徒手即開）：", rw - 4),
                    rx, ry + 2, StarfallCelesTheme.ACCENT, false);
            return;
        }

        if (activeTabIndex == 2) {
            List<StarfallUiContent.TutorialCard> cards = activeTutorialList();
            if (cards.isEmpty()) return;
            if (tutorialIdx < 0 || tutorialIdx >= cards.size()) tutorialIdx = 0;
            StarfallUiContent.TutorialCard tc = cards.get(tutorialIdx);

            int boxH = Math.max(90, rh - 36);
            gg.fill(rx, ry, rx + rw, ry + boxH, 0x4A071521);
            StarfallCelesTheme.drawCornerBrackets(gg, rx, ry, rw, boxH, 6, StarfallCelesTheme.GREEN);

            int dy = ry + 6;
            int tw = rw - 12;
            gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                    "[" + tc.category + "] " + tc.title, tw), rx + 6, dy, StarfallCelesTheme.ACCENT, false);
            dy += 13;
            if (!tc.keybinds.isEmpty()) {
                gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                        "快捷鍵: " + tc.keybinds, tw), rx + 6, dy, StarfallCelesTheme.CYAN_INFO, false);
                dy += 13;
            }
            int stepNo = 1;
            for (String st : tc.steps) {
                for (var seq : this.font.split(Component.literal(stepNo + ". " + st), tw)) {
                    if (dy > ry + boxH - 22) break;
                    gg.drawString(this.font, seq, rx + 6, dy, StarfallCelesTheme.TEXT_BRIGHT, false);
                    dy += 11;
                }
                stepNo++;
            }
            if (!tc.tip.isEmpty()) {
                gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font,
                        "◆ " + tc.tip, tw), rx + 6, ry + boxH - 13, StarfallCelesTheme.GREEN, false);
            }
            return;
        }

        // Tab 0 Mini Tactical Radar
        int rs = 86;
        gg.fill(rx, ry + 2, rx + rs, ry + 2 + rs, 0x6606111B);
        StarfallCelesTheme.drawCornerBrackets(gg, rx, ry + 2, rs, rs, 6, StarfallCelesTheme.CYAN_INFO);
        int rcx = rx + rs / 2;
        int rcy = ry + 2 + rs / 2;
        gg.fill(rcx, ry + 6, rcx + 1, ry + rs - 2, 0x3338BDF8);
        gg.fill(rx + 4, rcy, rx + rs - 4, rcy + 1, 0x3338BDF8);

        List<StarfallWaypointPrefs.MapWaypoint> wps = StarfallWaypointPrefs.getWaypoints();
        Minecraft mc = Minecraft.getInstance();
        double pxPos = mc.player != null ? mc.player.getX() : 0.0;
        double pzPos = mc.player != null ? mc.player.getZ() : 0.0;
        for (StarfallWaypointPrefs.MapWaypoint wp : wps) {
            int dx = (int) Math.round((wp.x - pxPos) * 0.06);
            int dz = (int) Math.round((wp.z - pzPos) * 0.06);
            int mx = Math.max(rx + 5, Math.min(rx + rs - 5, rcx + dx));
            int my = Math.max(ry + 7, Math.min(ry + rs - 3, rcy + dz));
            int col = "citadel".equals(wp.origin) ? StarfallCelesTheme.RED
                    : ("base".equals(wp.origin) ? StarfallCelesTheme.ACCENT : StarfallCelesTheme.GREEN);
            gg.fill(mx - 1, my - 1, mx + 2, my + 2, col);
        }
        gg.fill(rcx - 2, rcy - 2, rcx + 2, rcy + 2, 0xFFFFFFFF);

        StarfallHoloNetwork.SyncTelemetryPayload tel = StarfallHudClient.getCachedTelemetry();
        String mineLine = (tel != null && tel.miningOutpostsTotal() > 0)
                ? ("■礦哨 " + tel.miningOutpostsFriendly() + "/" + tel.miningOutpostsTotal()
                + " | 待運 " + tel.miningCratesReady() + "箱 | 六大戰術火力信標：")
                : "六大指揮官戰術火力支援信標：";
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, mineLine, rw - 4),
                rx, ry + rs + 7, StarfallCelesTheme.ACCENT, false);
    }
}
