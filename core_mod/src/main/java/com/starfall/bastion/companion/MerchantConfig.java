package com.starfall.bastion.companion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java hot-reloadable configuration for Phase 5 base specialist merchants,
 * 6 class tactical rigs, and smart ammo/plate refill pricing (`config/starfall/merchants.json`).
 */
public record MerchantConfig(
        double merchantSnapBackRadius,
        long medbayHealCreditsCost,
        Map<String, MerchantDef> merchants,
        int classSwitchCooldownSeconds,
        Map<String, ClassRigDef> classes,
        SmartRefillConfig smartRefill
) {
    public record OfferDef(
            String offerId,
            String label,
            String itemId,
            int count,
            String gunId,
            int gunAmmo,
            String gunFireMode,
            String attachmentId,
            String ammoId,
            long creditsCost,
            int alloyCost,
            long techCoresCost,
            String billingMode,
            int minSlotTier,
            boolean isVehicle,
            String vehicleEntityId
    ) {
        public OfferDef(
                String offerId, String label, String itemId, int count,
                String gunId, int gunAmmo, String gunFireMode, String attachmentId, String ammoId,
                long creditsCost, int alloyCost, long techCoresCost, String billingMode, int minSlotTier, boolean isVehicle
        ) {
            this(offerId, label, itemId, count, gunId, gunAmmo, gunFireMode, attachmentId, ammoId,
                    creditsCost, alloyCost, techCoresCost, billingMode, minSlotTier, isVehicle, "");
        }

        public boolean isTeamSplit() {
            return "team_split".equalsIgnoreCase(billingMode);
        }
    }

    public record MerchantDef(
            String merchantId,
            String label,
            String slotId,
            List<OfferDef> offers
    ) {
        public OfferDef findOffer(String offerId) {
            if (offerId == null) return null;
            for (OfferDef o : offers) {
                if (o.offerId().equalsIgnoreCase(offerId.trim())) return o;
            }
            return null;
        }
    }

    public record ClassRigDef(
            String classId,
            String label,
            String rigItemId,
            double speedBonus,
            double armorBonus,
            double knockbackResistance,
            double blastDamageMult,
            double reviveSpeedMult,
            int hasteAmplifier,
            double rangedHostileDamageMult
    ) {}

    public record CaliberRefillRule(int targetRounds, double creditsPerRound) {}

    public record SmartRefillConfig(
            int armorPlateTargetCount,
            long armorPlateCreditsEach,
            int medkitTargetCount,
            long medkitCreditsEach,
            int defaultTargetRounds,
            double defaultCreditsPerRound,
            Map<String, CaliberRefillRule> calibers
    ) {
        public CaliberRefillRule ruleFor(String ammoId) {
            if (ammoId != null) {
                CaliberRefillRule direct = calibers.get(ammoId.trim().toLowerCase(Locale.ROOT));
                if (direct != null) return direct;
            }
            return new CaliberRefillRule(defaultTargetRounds, defaultCreditsPerRound);
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static MerchantConfig defaults() {
        Map<String, MerchantDef> ms = new LinkedHashMap<>();
        ms.put("gunsmith", new MerchantDef("gunsmith", "軍械槍匠", "arms_logistics", List.of(
                new OfferDef("glock_17", "Glock 17 手槍", "tacz:modern_kinetic_gun", 1, "tacz:glock_17", 17, "SEMI", "", "", 45L, 0, 0L, "personal", 0, false),
                new OfferDef("ump45", "UMP45 衝鋒槍", "tacz:modern_kinetic_gun", 1, "tacz:ump45", 25, "AUTO", "", "", 70L, 0, 0L, "personal", 0, false),
                new OfferDef("m4a1", "M4A1 制式卡賓", "tacz:modern_kinetic_gun", 1, "tacz:m4a1", 30, "AUTO", "", "", 95L, 0, 0L, "personal", 0, false),
                new OfferDef("ak47", "AK-47 突擊步槍", "tacz:modern_kinetic_gun", 1, "tacz:ak47", 30, "AUTO", "", "", 95L, 0, 0L, "personal", 0, false),
                new OfferDef("m700", "M700 精準步槍", "tacz:modern_kinetic_gun", 1, "tacz:m700", 5, "SEMI", "", "", 130L, 1, 0L, "personal", 1, false),
                new OfferDef("m249", "M249 班用機槍", "tacz:modern_kinetic_gun", 1, "tacz:m249", 75, "AUTO", "", "", 180L, 2, 0L, "personal", 1, false),
                new OfferDef("rpg7", "RPG-7 火箭筒", "tacz:modern_kinetic_gun", 1, "tacz:rpg7", 1, "SEMI", "", "", 240L, 4, 1L, "personal", 2, false),
                new OfferDef("sight_coyote", "Coyote 紅點瞄具", "tacz:attachment", 1, "", 0, "", "tacz:sight_coyote", "", 25L, 0, 0L, "personal", 0, false),
                new OfferDef("scope_acog", "ACOG TA31 4×倍鏡", "tacz:attachment", 1, "", 0, "", "tacz:scope_acog_ta31", "", 45L, 0, 0L, "personal", 0, false),
                new OfferDef("muzzle_silencer", "KAC QD 滅音器", "tacz:attachment", 1, "", 0, "", "tacz:muzzle_silencer_knight_qd", "", 50L, 1, 0L, "personal", 1, false),
                new OfferDef("armor_plate_pack", "防彈插板 ×4", "superbwarfare:armor_plate", 4, "", 0, "", "", "", 32L, 0, 0L, "personal", 0, false)
        )));
        ms.put("quartermaster", new MerchantDef("quartermaster", "軍需物流官", "ae2_logistics_center", List.of(
                new OfferDef("foxhole_crate", "散兵坑工兵貨箱", "starfall_bastion:foxhole_crate", 1, "", 0, "", "", "", 35L, 0, 0L, "team_split", 0, false),
                new OfferDef("bunker_crate", "鋼板掩體堡壘貨箱", "starfall_bastion:bunker_crate", 1, "", 0, "", "", "", 60L, 2, 0L, "team_split", 0, false),
                new OfferDef("mg_emplacement", "重機槍陣地貨箱", "starfall_bastion:mg_emplacement", 1, "", 0, "", "", "", 90L, 3, 0L, "team_split", 0, false),
                new OfferDef("field_artillery", "野戰火砲陣地貨箱", "starfall_bastion:field_artillery", 1, "", 0, "", "", "", 180L, 6, 1L, "team_split", 1, false),
                new OfferDef("repair_hammer", "戰術建築維修槌", "starfall_bastion:repair_hammer", 1, "", 0, "", "", "", 30L, 0, 0L, "team_split", 0, false),
                new OfferDef("sapper_shovel", "工兵戰術鍬", "starfall_bastion:sapper_shovel", 1, "", 0, "", "", "", 30L, 0, 0L, "team_split", 0, false),
                new OfferDef("sapper_axe", "工兵破障斧", "starfall_bastion:sapper_axe", 1, "", 0, "", "", "", 30L, 0, 0L, "team_split", 0, false),
                new OfferDef("modern_turret", "現代自動哨戒砲塔", "tacz_turrets:modern_turret", 1, "", 0, "", "", "", 160L, 4, 1L, "team_split", 1, false),
                new OfferDef("sandbag_pack", "戰地沙包 ×16", "superbwarfare:sandbag", 16, "", 0, "", "", "", 20L, 0, 0L, "team_split", 0, false),
                new OfferDef("barbed_wire_pack", "防步兵鐵絲網 ×16", "superbwarfare:barbed_wire", 16, "", 0, "", "", "", 24L, 0, 0L, "team_split", 0, false),
                new OfferDef("ammo_556_bulk", "5.56mm 彈藥箱 ×60", "tacz:ammo", 60, "", 0, "", "", "tacz:556x45", 32L, 0, 0L, "personal", 0, false),
                new OfferDef("ration_pack", "戰地醫療口糧 ×8", "starfall_bastion:ration_can", 8, "", 0, "", "", "", 18L, 0, 0L, "personal", 0, false),
                new OfferDef("nvg_goggles", "戰術雙目夜視儀", "starfall_bastion:nvg_goggles", 1, "", 0, "", "", "", 65L, 0, 0L, "personal", 0, false)
        )));
        ms.put("barracks_officer", new MerchantDef("barracks_officer", "兵營徵兵官", "barracks_quarters", List.of()));
        ms.put("medic_officer", new MerchantDef("medic_officer", "戰地醫官", "field_hospital", List.of(
                new OfferDef("self_revive_injector", "緊急自救注射針", "starfall_bastion:self_revive_injector", 1, "", 0, "", "", "", 40L, 0, 0L, "personal", 0, false),
                new OfferDef("medical_kit", "戰地醫療包 ×2", "superbwarfare:medical_kit", 2, "", 0, "", "", "", 24L, 0, 0L, "personal", 0, false),
                new OfferDef("medical_supply_crate", "戰地醫療補給箱", "starfall_bastion:medical_supply_crate", 1, "", 0, "", "", "", 65L, 1, 0L, "team_split", 0, false)
        )));
        ms.put("vehicle_engineer", new MerchantDef("vehicle_engineer", "載具工兵長", "airpad_radar", List.of(
                new OfferDef("crowbar", "戰術撬棍", "superbwarfare:crowbar", 1, "", 0, "", "", "", 25L, 0, 0L, "personal", 0, false),
                new OfferDef("large_battery_pack", "大型載具電池組", "superbwarfare:large_battery_pack", 1, "", 0, "", "", "", 45L, 0, 0L, "personal", 0, false),
                new OfferDef("heavy_ammo_pack", "重武器通用彈藥 ×64", "superbwarfare:heavy_ammo", 64, "", 0, "", "", "", 36L, 0, 0L, "personal", 0, false),
                new OfferDef("large_shell_he", "大型高爆砲彈 (HE) ×8", "superbwarfare:large_shell_he", 8, "", 0, "", "", "", 48L, 0, 0L, "personal", 0, false),
                new OfferDef("veh_truck", "軍用補給卡車", "superbwarfare:container", 1, "", 0, "", "", "", 180L, 4, 0L, "team_split", 0, true, "superbwarfare:truck"),
                new OfferDef("veh_lav_150", "LAV-150 裝甲車", "superbwarfare:container", 1, "", 0, "", "", "", 320L, 10, 1L, "team_split", 1, true, "superbwarfare:lav_150"),
                new OfferDef("veh_ah_6", "AH-6 武裝直升機", "superbwarfare:container", 1, "", 0, "", "", "", 480L, 16, 2L, "team_split", 2, true, "superbwarfare:ah_6")
        )));

        Map<String, ClassRigDef> cls = new LinkedHashMap<>();
        cls.put("rifleman", new ClassRigDef("rifleman", "突擊步槍兵 (Rifleman)", "starfall_bastion:rig_assault", 0.08, 2.0, 0.0, 1.0, 1.0, -1, 1.05));
        cls.put("heavy", new ClassRigDef("heavy", "重裝火力手 (Heavy)", "starfall_bastion:rig_heavy", 0.0, 6.0, 0.45, 0.85, 1.0, -1, 1.0));
        cls.put("at", new ClassRigDef("at", "反裝甲手 (AT)", "starfall_bastion:rig_at", 0.02, 4.0, 0.25, 0.55, 1.0, -1, 1.0));
        cls.put("medic", new ClassRigDef("medic", "戰地醫護 (Medic)", "starfall_bastion:rig_medic", 0.10, 2.0, 0.0, 1.0, 1.75, -1, 1.0));
        cls.put("marksman", new ClassRigDef("marksman", "精準射手 (Marksman)", "starfall_bastion:rig_marksman", 0.12, 1.0, 0.0, 1.0, 1.0, -1, 1.20));
        cls.put("sapper", new ClassRigDef("sapper", "前線工兵 (Sapper)", "starfall_bastion:rig_sapper", 0.04, 4.0, 0.15, 0.75, 1.0, 0, 1.0));

        Map<String, CaliberRefillRule> cal = new LinkedHashMap<>();
        cal.put("tacz:9mm", new CaliberRefillRule(128, 0.35));
        cal.put("tacz:45acp", new CaliberRefillRule(120, 0.40));
        cal.put("tacz:556x45", new CaliberRefillRule(150, 0.50));
        cal.put("tacz:762x39", new CaliberRefillRule(120, 0.60));
        cal.put("tacz:12g", new CaliberRefillRule(64, 0.75));
        cal.put("tacz:308", new CaliberRefillRule(60, 0.90));
        cal.put("tacz:rpg_rocket", new CaliberRefillRule(6, 14.0));

        SmartRefillConfig sr = new SmartRefillConfig(6, 8L, 2, 12L, 120, 0.50, Collections.unmodifiableMap(cal));

        return new MerchantConfig(
                1.5, 10L,
                Collections.unmodifiableMap(ms),
                30,
                Collections.unmodifiableMap(cls),
                sr
        );
    }

    public MerchantDef merchant(String id) {
        if (id == null) return null;
        return merchants.get(id.trim().toLowerCase(Locale.ROOT));
    }

    public ClassRigDef classRig(String id) {
        if (id == null) return null;
        return classes.get(id.trim().toLowerCase(Locale.ROOT));
    }

    public static MerchantConfig loadOrCreate(Path file) throws IOException {
        MerchantConfig def = defaults();
        if (!Files.exists(file)) {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.writeString(file, toPrettyJson(def) + "\n", StandardCharsets.UTF_8);
            return def;
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        JsonElement el = JsonParser.parseString(raw);
        if (el == null || !el.isJsonObject()) {
            throw new IllegalArgumentException("Expected JSON object in merchants.json");
        }
        return parse(el.getAsJsonObject(), def);
    }

    public static MerchantConfig parse(JsonObject o, MerchantConfig fb) {
        double snap = Math.max(0.5, getDouble(o, "merchantSnapBackRadius", fb.merchantSnapBackRadius()));
        long healCost = Math.max(0L, getLong(o, "medbayHealCreditsCost", fb.medbayHealCreditsCost()));
        int switchCd = Math.max(0, getInt(o, "classSwitchCooldownSeconds", fb.classSwitchCooldownSeconds()));

        Map<String, MerchantDef> ms = new LinkedHashMap<>();
        if (o.has("merchants")) {
            if (!o.get("merchants").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'merchants'");
            }
            JsonObject mo = o.getAsJsonObject("merchants");
            for (String key : mo.keySet()) {
                if (!mo.get(key).isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for merchant '" + key + "'");
                }
                String norm = key.trim().toLowerCase(Locale.ROOT);
                JsonObject m = mo.getAsJsonObject(key);
                MerchantDef base = fb.merchants().get(norm);
                String label = getStr(m, "label", base != null ? base.label() : norm);
                String slotId = getStr(m, "slotId", base != null ? base.slotId() : "");
                List<OfferDef> offers = new ArrayList<>();
                if (m.has("offers")) {
                    if (!m.get("offers").isJsonArray()) {
                        throw new IllegalArgumentException("Expected array for offers in merchant '" + norm + "'");
                    }
                    JsonArray arr = m.getAsJsonArray("offers");
                    for (JsonElement elem : arr) {
                        if (!elem.isJsonObject()) {
                            throw new IllegalArgumentException("Expected object in offers for merchant '" + norm + "'");
                        }
                        JsonObject ov = elem.getAsJsonObject();
                        String oid = getStr(ov, "offerId", "").trim().toLowerCase(Locale.ROOT);
                        if (oid.isEmpty()) {
                            throw new IllegalArgumentException("Offer missing offerId in merchant '" + norm + "'");
                        }
                        String bMode = getStr(ov, "billingMode", "personal").trim().toLowerCase(Locale.ROOT);
                        if (!"personal".equals(bMode) && !"team_split".equals(bMode)) {
                            throw new IllegalArgumentException("Invalid billingMode '" + bMode + "' in offer '" + oid + "'");
                        }
                        offers.add(new OfferDef(
                                oid,
                                getStr(ov, "label", oid),
                                getStr(ov, "itemId", ""),
                                Math.max(1, Math.min(256, getInt(ov, "count", 1))),
                                getStr(ov, "gunId", ""),
                                Math.max(0, getInt(ov, "gunAmmo", 0)),
                                getStr(ov, "gunFireMode", "AUTO"),
                                getStr(ov, "attachmentId", ""),
                                getStr(ov, "ammoId", ""),
                                Math.max(0L, getLong(ov, "creditsCost", 0L)),
                                Math.max(0, getInt(ov, "alloyCost", 0)),
                                Math.max(0L, getLong(ov, "techCoresCost", 0L)),
                                bMode,
                                Math.max(0, Math.min(5, getInt(ov, "minSlotTier", 0))),
                                getBool(ov, "isVehicle", false),
                                getStr(ov, "vehicleEntityId", "")
                        ));
                    }
                } else if (base != null) {
                    offers.addAll(base.offers());
                }
                ms.put(norm, new MerchantDef(norm, label, slotId, Collections.unmodifiableList(offers)));
            }
        } else {
            ms.putAll(fb.merchants());
        }

        Map<String, ClassRigDef> cls = new LinkedHashMap<>();
        if (o.has("classes")) {
            if (!o.get("classes").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'classes'");
            }
            JsonObject co = o.getAsJsonObject("classes");
            if (co.size() == 0) {
                throw new IllegalArgumentException("merchants.json 'classes' cannot be empty");
            }
            for (String key : co.keySet()) {
                if (!co.get(key).isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for class '" + key + "'");
                }
                String norm = key.trim().toLowerCase(Locale.ROOT);
                ClassRigDef base = fb.classes().getOrDefault(norm,
                        fb.classes().getOrDefault("rifleman", defaults().classes().get("rifleman")));
                JsonObject c = co.getAsJsonObject(key);
                cls.put(norm, new ClassRigDef(
                        norm,
                        getStr(c, "label", base.label()),
                        getStr(c, "rigItemId", base.rigItemId()),
                        Math.max(0.0, Math.min(0.5, getDouble(c, "speedBonus", base.speedBonus()))),
                        Math.max(0.0, Math.min(20.0, getDouble(c, "armorBonus", base.armorBonus()))),
                        Math.max(0.0, Math.min(1.0, getDouble(c, "knockbackResistance", base.knockbackResistance()))),
                        Math.max(0.1, Math.min(2.0, getDouble(c, "blastDamageMult", base.blastDamageMult()))),
                        Math.max(0.5, Math.min(4.0, getDouble(c, "reviveSpeedMult", base.reviveSpeedMult()))),
                        Math.max(-1, Math.min(3, getInt(c, "hasteAmplifier", base.hasteAmplifier()))),
                        Math.max(0.5, Math.min(2.0, getDouble(c, "rangedHostileDamageMult", base.rangedHostileDamageMult())))
                ));
            }
        } else {
            cls.putAll(fb.classes());
        }

        SmartRefillConfig sr = fb.smartRefill();
        if (o.has("smartRefill")) {
            if (!o.get("smartRefill").isJsonObject()) {
                throw new IllegalArgumentException("Expected object for 'smartRefill'");
            }
            JsonObject sro = o.getAsJsonObject("smartRefill");
            Map<String, CaliberRefillRule> cals = new LinkedHashMap<>(sr.calibers());
            if (sro.has("calibers")) {
                if (!sro.get("calibers").isJsonObject()) {
                    throw new IllegalArgumentException("Expected object for 'smartRefill.calibers'");
                }
                JsonObject calo = sro.getAsJsonObject("calibers");
                for (String ck : calo.keySet()) {
                    if (!calo.get(ck).isJsonObject()) {
                        throw new IllegalArgumentException("Expected object for caliber '" + ck + "'");
                    }
                    JsonObject cv = calo.getAsJsonObject(ck);
                    String normC = ck.trim().toLowerCase(Locale.ROOT);
                    CaliberRefillRule cb = cals.getOrDefault(normC, new CaliberRefillRule(sr.defaultTargetRounds(), sr.defaultCreditsPerRound()));
                    cals.put(normC, new CaliberRefillRule(
                            Math.max(1, getInt(cv, "targetRounds", cb.targetRounds())),
                            Math.max(0.0, getDouble(cv, "creditsPerRound", cb.creditsPerRound()))
                    ));
                }
            }
            sr = new SmartRefillConfig(
                    Math.max(0, getInt(sro, "armorPlateTargetCount", sr.armorPlateTargetCount())),
                    Math.max(0L, getLong(sro, "armorPlateCreditsEach", sr.armorPlateCreditsEach())),
                    Math.max(0, getInt(sro, "medkitTargetCount", sr.medkitTargetCount())),
                    Math.max(0L, getLong(sro, "medkitCreditsEach", sr.medkitCreditsEach())),
                    Math.max(1, getInt(sro, "defaultTargetRounds", sr.defaultTargetRounds())),
                    Math.max(0.0, getDouble(sro, "defaultCreditsPerRound", sr.defaultCreditsPerRound())),
                    Collections.unmodifiableMap(cals)
            );
        }

        return new MerchantConfig(
                snap, healCost,
                Collections.unmodifiableMap(ms),
                switchCd,
                Collections.unmodifiableMap(cls),
                sr
        );
    }

    public static String toPrettyJson(MerchantConfig c) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("merchantSnapBackRadius", c.merchantSnapBackRadius());
        root.put("medbayHealCreditsCost", c.medbayHealCreditsCost());
        Map<String, Object> mm = new LinkedHashMap<>();
        for (MerchantDef m : c.merchants().values()) {
            Map<String, Object> mo = new LinkedHashMap<>();
            mo.put("label", m.label());
            mo.put("slotId", m.slotId());
            List<Map<String, Object>> ol = new ArrayList<>();
            for (OfferDef ov : m.offers()) {
                Map<String, Object> oo = new LinkedHashMap<>();
                oo.put("offerId", ov.offerId());
                oo.put("label", ov.label());
                oo.put("itemId", ov.itemId());
                oo.put("count", ov.count());
                oo.put("gunId", ov.gunId());
                oo.put("gunAmmo", ov.gunAmmo());
                oo.put("gunFireMode", ov.gunFireMode());
                oo.put("attachmentId", ov.attachmentId());
                oo.put("ammoId", ov.ammoId());
                oo.put("creditsCost", ov.creditsCost());
                oo.put("alloyCost", ov.alloyCost());
                oo.put("techCoresCost", ov.techCoresCost());
                oo.put("billingMode", ov.billingMode());
                oo.put("minSlotTier", ov.minSlotTier());
                oo.put("isVehicle", ov.isVehicle());
                oo.put("vehicleEntityId", ov.vehicleEntityId() == null ? "" : ov.vehicleEntityId());
                ol.add(oo);
            }
            mo.put("offers", ol);
            mm.put(m.merchantId(), mo);
        }
        root.put("merchants", mm);
        root.put("classSwitchCooldownSeconds", c.classSwitchCooldownSeconds());
        Map<String, Object> cm = new LinkedHashMap<>();
        for (ClassRigDef cr : c.classes().values()) {
            Map<String, Object> co = new LinkedHashMap<>();
            co.put("label", cr.label());
            co.put("rigItemId", cr.rigItemId());
            co.put("speedBonus", cr.speedBonus());
            co.put("armorBonus", cr.armorBonus());
            co.put("knockbackResistance", cr.knockbackResistance());
            co.put("blastDamageMult", cr.blastDamageMult());
            co.put("reviveSpeedMult", cr.reviveSpeedMult());
            co.put("hasteAmplifier", cr.hasteAmplifier());
            co.put("rangedHostileDamageMult", cr.rangedHostileDamageMult());
            cm.put(cr.classId(), co);
        }
        root.put("classes", cm);
        Map<String, Object> sro = new LinkedHashMap<>();
        sro.put("armorPlateTargetCount", c.smartRefill().armorPlateTargetCount());
        sro.put("armorPlateCreditsEach", c.smartRefill().armorPlateCreditsEach());
        sro.put("medkitTargetCount", c.smartRefill().medkitTargetCount());
        sro.put("medkitCreditsEach", c.smartRefill().medkitCreditsEach());
        sro.put("defaultTargetRounds", c.smartRefill().defaultTargetRounds());
        sro.put("defaultCreditsPerRound", c.smartRefill().defaultCreditsPerRound());
        Map<String, Object> cals = new LinkedHashMap<>();
        for (Map.Entry<String, CaliberRefillRule> e : c.smartRefill().calibers().entrySet()) {
            Map<String, Object> cv = new LinkedHashMap<>();
            cv.put("targetRounds", e.getValue().targetRounds());
            cv.put("creditsPerRound", e.getValue().creditsPerRound());
            cals.put(e.getKey(), cv);
        }
        sro.put("calibers", cals);
        root.put("smartRefill", sro);
        return GSON.toJson(root);
    }

    private static int getInt(JsonObject o, String k, int fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected exact integer for '" + k + "'");
        }
        return (int) d;
    }

    private static long getLong(JsonObject o, String k, long fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected integer for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d) || d != Math.rint(d)) {
            throw new IllegalArgumentException("Expected exact integer for '" + k + "'");
        }
        return el.getAsLong();
    }

    private static double getDouble(JsonObject o, String k, double fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Expected number for '" + k + "'");
        }
        double d = el.getAsDouble();
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Expected finite number for '" + k + "'");
        }
        return d;
    }

    private static boolean getBool(JsonObject o, String k, boolean fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException("Expected boolean for '" + k + "'");
        }
        return el.getAsBoolean();
    }

    private static String getStr(JsonObject o, String k, String fb) {
        if (!o.has(k)) return fb;
        JsonElement el = o.get(k);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected string for '" + k + "'");
        }
        return el.getAsString();
    }
}
