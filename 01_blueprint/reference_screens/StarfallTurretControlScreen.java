package com.starfall.bridge.client;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * S20 Onsite TaCZ Automated Sentry Turret Servo & 34x34 Chiral Weapon Mount Screen (StarfallTurretControlScreen).
 *
 * <p>Completely retires legacy "0-copper lever dummy shop" hacks!
 * Uses 34x34 Chiral Gold Floating Item Shelves (addShelfItem -> drawChiralItemShelf) for infinite-ammo
 * main gun mounting, plus 4 direct-click isometric Chiral servo pillars (dmg / acc / servo / rof).
 */
public final class StarfallTurretControlScreen extends StarfallChiralBaseScreen {
    private record GunMountOption(String gunId, String fallbackItemId, String title, String subtitle) {
    }

    private static final GunMountOption[] GUN_OPTIONS = new GunMountOption[]{
            new GunMountOption("tacz:m249", "minecraft:crossbow", "M249 班用輕機槍", "無限供彈・高射速屍潮壓制"),
            new GunMountOption("tacz:rpk", "minecraft:bow", "RPK 重管壓制機槍", "無限供彈・中程穩定連射"),
            new GunMountOption("tacz:scar_h", "minecraft:trident", "SCAR-H 重型戰鬥步槍", "無限供彈・高穿甲精準點射"),
            new GunMountOption("tacz:m95", "minecraft:spyglass", "M95 反器材重型狙擊砲", "無限供彈・特感與突變體狙殺")
    };

    private static final Map<String, ItemStack> ICON_CACHE = new HashMap<>();

    private final int turretEntityId;
    private int chassisTier = 1;
    private String mountedGunId = "tacz:m249";
    private boolean turretActive = true;
    private int turretKills = 0;
    private int statDmg = 1;
    private int statAcc = 1;
    private int statServo = 1;
    private int statRof = 1;

    public StarfallTurretControlScreen(BlockPos pos, String json) {
        this(pos, -1, json);
    }

    public StarfallTurretControlScreen(BlockPos pos, int entityId, String json) {
        super("S20", "turret_ctrl", Component.literal("TaCZ 自動哨戒砲塔 — 34×34 主砲選配 & 四維伺服終端"), pos, entityId, json);
        this.turretEntityId = entityId;
        this.chassisTier = Math.max(1, StarfallHudClient.getTelemetryTurretLv());
        this.turretKills = Math.max(0, StarfallHudClient.getTelemetryTurretKills());
        parseSnapshot(json);
    }

    private void parseSnapshot(String json) {
        try {
            if (json == null || json.isEmpty()) return;
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            if (obj.has("chassisTier")) chassisTier = Math.max(1, Math.min(4, obj.get("chassisTier").getAsInt()));
            else if (obj.has("turretLv")) chassisTier = Math.max(1, Math.min(4, obj.get("turretLv").getAsInt()));
            if (obj.has("mountedGunId") && !obj.get("mountedGunId").isJsonNull()) {
                mountedGunId = obj.get("mountedGunId").getAsString();
            }
            if (obj.has("turretActive")) turretActive = obj.get("turretActive").getAsBoolean();
            if (obj.has("turretKills")) turretKills = Math.max(0, obj.get("turretKills").getAsInt());
            if (obj.has("statDmg")) statDmg = Math.max(1, Math.min(5, obj.get("statDmg").getAsInt()));
            if (obj.has("statAcc")) statAcc = Math.max(1, Math.min(5, obj.get("statAcc").getAsInt()));
            if (obj.has("statServo")) statServo = Math.max(1, Math.min(5, obj.get("statServo").getAsInt()));
            if (obj.has("statRof")) statRof = Math.max(1, Math.min(5, obj.get("statRof").getAsInt()));
        } catch (Throwable ignored) {
        }
    }

    private static ItemStack resolveGunIcon(GunMountOption opt) {
        return ICON_CACHE.computeIfAbsent(opt.gunId(), k -> {
            ResourceLocation taczGunItem = ResourceLocation.tryParse("tacz:modern_kinetic_gun");
            if (taczGunItem != null && BuiltInRegistries.ITEM.containsKey(taczGunItem)) {
                ItemStack st = new ItemStack(BuiltInRegistries.ITEM.get(taczGunItem), 1);
                CompoundTag tag = new CompoundTag();
                tag.putString("GunId", opt.gunId());
                tag.putString("GunFireMode", "AUTO");
                st.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
                return st;
            }
            ResourceLocation fb = ResourceLocation.tryParse(opt.fallbackItemId());
            if (fb != null && BuiltInRegistries.ITEM.containsKey(fb)) {
                return new ItemStack(BuiltInRegistries.ITEM.get(fb), 1);
            }
            return new ItemStack(Items.CROSSBOW, 1);
        });
    }

    private String entityPayload(String extraPairs) {
        String base = "\"entityId\":" + turretEntityId;
        if (extraPairs == null || extraPairs.isEmpty()) return "{" + base + "}";
        return "{" + base + "," + extraPairs + "}";
    }

    @Override
    protected EchoPointCloudRenderer.ModelKind echoModelKind() {
        return EchoPointCloudRenderer.ModelKind.TURRET;
    }

    @Override
    protected int echoModelTier() {
        return chassisTier;
    }

    @Override
    protected String echoTopCaption() {
        return isAlertMode() ? "ECHO // 電網斷電・砲塔停擺!" : ("ECHO // 哨戒砲塔座架 T" + chassisTier + "/4");
    }

    @Override
    protected String echoPrimaryActionId() {
        return "upgrade_turret_chassis";
    }

    @Override
    protected String echoPrimaryPayloadJson() {
        return entityPayload("\"targetTier\":" + Math.min(4, chassisTier + 1));
    }

    @Override
    protected String echoHoverHint() {
        return chassisTier >= 4
                ? "哨戒砲塔已達 T4 戰術重裝座架"
                : ("直點 3D 砲塔模型：升階砲塔裝甲座架 T" + chassisTier + "→T" + (chassisTier + 1));
    }

    @Override
    protected List<ChiralPillarRenderer.PillarSpec> buildPillars() {
        List<ChiralPillarRenderer.PillarSpec> list = new ArrayList<>(4);
        list.add(new ChiralPillarRenderer.PillarSpec(
                "火力伺服",
                "Lv" + statDmg,
                Math.max(0.2F, statDmg / 5.0F),
                StarfallCelesTheme.ACCENT_2,
                "▲",
                "turret_stat_dmg",
                entityPayload("\"stat\":\"dmg\",\"nextLv\":" + Math.min(5, statDmg + 1)),
                "直點光柱：強化砲塔膛壓與單發破甲傷害 (Lv" + statDmg + "→Lv" + Math.min(5, statDmg + 1) + ")"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "精準光學",
                "Lv" + statAcc,
                Math.max(0.2F, statAcc / 5.0F),
                StarfallCelesTheme.CYAN_INFO,
                "▲",
                "turret_stat_acc",
                entityPayload("\"stat\":\"acc\",\"nextLv\":" + Math.min(5, statAcc + 1)),
                "直點光柱：強化雷射測距與遠距散射收斂 (Lv" + statAcc + "→Lv" + Math.min(5, statAcc + 1) + ")"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "轉向馬達",
                "Lv" + statServo,
                Math.max(0.2F, statServo / 5.0F),
                StarfallCelesTheme.GREEN,
                "▲",
                "turret_stat_servo",
                entityPayload("\"stat\":\"servo\",\"nextLv\":" + Math.min(5, statServo + 1)),
                "直點光柱：強化水平／俯仰追瞄轉向角速度 (Lv" + statServo + "→Lv" + Math.min(5, statServo + 1) + ")"
        ));
        list.add(new ChiralPillarRenderer.PillarSpec(
                "射速冷卻",
                "Lv" + statRof,
                Math.max(0.2F, statRof / 5.0F),
                StarfallCelesTheme.ACCENT,
                "▲",
                "turret_stat_rof",
                entityPayload("\"stat\":\"rof\",\"nextLv\":" + Math.min(5, statRof + 1)),
                "直點光柱：強化槍管散熱與循環射速 (Lv" + statRof + "→Lv" + Math.min(5, statRof + 1) + ")"
        ));
        return list;
    }

    @Override
    protected void buildRightStrandControls(int rx, int ry, int rw, int rh) {
        int y = ry + 18;
        int gap = 4;
        int halfW = (rw - gap) / 2;

        // 4 Mandatory 34x34 Chiral Gold Floating Item Shelves (2x2 or 4 stacked rows; 4 stacked 38px shelves = 164px!)
        int shelfH = 38;
        for (int i = 0; i < GUN_OPTIONS.length; i++) {
            final GunMountOption opt = GUN_OPTIONS[i];
            boolean sel = opt.gunId().equalsIgnoreCase(mountedGunId);
            ItemStack icon = resolveGunIcon(opt);
            addShelfItem(
                    rx,
                    y + i * (shelfH + 3),
                    rw,
                    shelfH,
                    icon,
                    "∞",
                    (sel ? "★ [已掛載] " : "") + opt.title(),
                    opt.subtitle(),
                    sel,
                    true,
                    () -> {
                        this.mountedGunId = opt.gunId();
                        sendTerminalAction("mount_turret_weapon", entityPayload("\"gunId\":\"" + opt.gunId() + "\""));
                    },
                    "點擊 34×34 開羅爾金槍架：為此哨戒砲塔換裝無限供彈主砲 " + opt.title()
            );
        }

        int btnY = y + GUN_OPTIONS.length * (shelfH + 3) + 4;
        String upgText = chassisTier >= 4 ? "座架已滿階 (T4)" : ("▲ 升階座架 T" + chassisTier + "→T" + (chassisTier + 1));
        addStrandButton(rx, btnY, halfW, 20, upgText, StarfallCelesTheme.ACCENT, chassisTier < 4,
                () -> sendTerminalAction("upgrade_turret_chassis", entityPayload("\"targetTier\":" + Math.min(4, chassisTier + 1))),
                "由廢鐵座架升級至現代／重工／戰術複合裝甲座架");

        String fireLbl = turretActive ? "火控狀態 : 自動開火" : "火控狀態 : 安全待機";
        addStrandButton(rx + halfW + gap, btnY, halfW, 20, fireLbl,
                turretActive ? StarfallCelesTheme.GREEN : StarfallCelesTheme.GRAY, !isAlertMode(),
                () -> {
                    turretActive = !turretActive;
                    sendTerminalAction("toggle_turret_active", entityPayload("\"active\":" + turretActive));
                },
                "切換此哨戒砲塔自動索敵開火或靜默待機");
        btnY += 23;

        addStrandButton(rx, btnY, rw, 20, "♻ 0 銅無損安全拆卸回收砲塔入背包", StarfallCelesTheme.CYAN_INFO, true,
                () -> {
                    sendTerminalAction("reclaim_turret_zero_cost", entityPayload(""));
                    this.onClose();
                },
                "0 銅安全拆卸此座砲塔並完整保留已強化屬性，不破壞下方城牆或路面");
    }

    @Override
    protected void renderCustomRightContent(GuiGraphics gg, int rx, int ry, int rw, int rh, int mouseX, int mouseY, float partialTick) {
        String hdr = isAlertMode()
                ? "⚠ 電網天災停電中（手動重機槍不受影響，自動砲塔需復電）"
                : ("主砲 34×34 開羅爾懸浮選配架  |  累計擊殺: " + turretKills + "  |  點擊左下四光柱強化伺服");
        gg.drawString(this.font, StarfallCelesTheme.trimToFit(this.font, hdr, rw - 4),
                rx, ry + 4, isAlertMode() ? StarfallCelesTheme.RED : StarfallCelesTheme.TEXT_BRIGHT, false);
    }
}
