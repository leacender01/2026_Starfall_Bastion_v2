package com.starfall.bastion.companion;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.tacz.guns.api.TimelessAPI;
import com.tacz.guns.api.item.IAmmo;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.builder.AmmoItemBuilder;
import com.tacz.guns.resource.index.CommonAmmoIndex;
import com.tacz.guns.resource.index.CommonGunIndex;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Minimal Phase 5 6-Class Curios tactical rig passives + Smart Delta Ammo/Plate/Medkit refill.
 * Zero second-layer backpack container — preserves Phase 3 two-arm crate carry & aircraft heavy-crate ban.
 */
public final class ClassLoadoutAndRefillService {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallClassRig");
    private static final String CURIOS_CLASS_RIG_SLOT = "class_rig";

    private static final ResourceLocation MOD_SPEED = ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "class_rig_speed");
    private static final ResourceLocation MOD_ARMOR = ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "class_rig_armor");
    private static final ResourceLocation MOD_KB = ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "class_rig_kb_res");

    private static final Map<String, String> FALLBACK_GUN_AMMO = Map.ofEntries(
            Map.entry("tacz:glock_17", "tacz:9mm"),
            Map.entry("tacz:hk_mp5a5", "tacz:9mm"),
            Map.entry("tacz:ump45", "tacz:45acp"),
            Map.entry("tacz:vector45", "tacz:45acp"),
            Map.entry("tacz:m4a1", "tacz:556x45"),
            Map.entry("tacz:hk416d", "tacz:556x45"),
            Map.entry("tacz:scar_l", "tacz:556x45"),
            Map.entry("tacz:aug", "tacz:556x45"),
            Map.entry("tacz:m249", "tacz:556x45"),
            Map.entry("tacz:ak47", "tacz:762x39"),
            Map.entry("tacz:rpk", "tacz:762x39"),
            Map.entry("tacz:sks_tactical", "tacz:762x39"),
            Map.entry("tacz:spas_12", "tacz:12g"),
            Map.entry("tacz:aa12", "tacz:12g"),
            Map.entry("tacz:m700", "tacz:308"),
            Map.entry("tacz:scar_h", "tacz:308"),
            Map.entry("tacz:ai_awp", "tacz:308"),
            Map.entry("tacz:rpg7", "tacz:rpg_rocket")
    );

    private static volatile boolean curiosInit = false;
    private static Method mCuriosGetInv;
    private static Method mCuriosGetStacksHandler;
    private static Method mCuriosSetEquipped;
    private static Method mHandlerGetStacks;
    private static Method mDynGetSlots;
    private static Method mDynGetStack;
    private static Method mDynSetStack;

    private ClassLoadoutAndRefillService() {}

    private static synchronized void ensureCuriosReflection() {
        if (curiosInit) return;
        curiosInit = true;
        try {
            Class<?> cApi = Class.forName("top.theillusivec4.curios.api.CuriosApi");
            mCuriosGetInv = cApi.getMethod("getCuriosInventory", LivingEntity.class);
            Class<?> cInv = Class.forName("top.theillusivec4.curios.api.type.capability.ICuriosItemHandler");
            mCuriosGetStacksHandler = cInv.getMethod("getStacksHandler", String.class);
            mCuriosSetEquipped = cInv.getMethod("setEquippedCurio", String.class, int.class, ItemStack.class);
            Class<?> cStacks = Class.forName("top.theillusivec4.curios.api.type.inventory.ICurioStacksHandler");
            mHandlerGetStacks = cStacks.getMethod("getStacks");
            Class<?> cDyn = Class.forName("top.theillusivec4.curios.api.type.inventory.IDynamicStackHandler");
            mDynGetSlots = cDyn.getMethod("getSlots");
            mDynGetStack = cDyn.getMethod("getStackInSlot", int.class);
            mDynSetStack = cDyn.getMethod("setStackInSlot", int.class, ItemStack.class);
        } catch (Throwable t) {
            LOGGER.warn("[StarfallClassRig] Curios reflection unavailable: {}", t.toString());
        }
    }

    public static String getCurrentClassId(ServerPlayer sp) {
        if (sp == null || sp.getServer() == null) return "rifleman";
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        CompanionAndMerchantStore.PlayerClassRecord rec = data.getCompanionStore().getPlayerClass(sp.getUUID());
        return rec != null && rec.classId != null && !rec.classId.isBlank() ? rec.classId : "rifleman";
    }

    public static float getReviveSpeedMultiplier(ServerPlayer sp) {
        if (sp == null) return 1.0f;
        String cid = getCurrentClassId(sp);
        MerchantConfig.ClassRigDef def = StarfallConfig.get().merchants().classRig(cid);
        return def == null ? 1.0f : (float) Math.max(1.0, def.reviveSpeedMult());
    }

    public static CoreCampaignManager.ActionResult switchClass(ServerPlayer sp, String rawClassId, boolean bypassCooldown) {
        if (sp == null || sp.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可切換職業背架。");
        }
        MerchantConfig mCfg = StarfallConfig.get().merchants();
        String norm = rawClassId == null ? "" : rawClassId.trim().toLowerCase(Locale.ROOT);
        if ("assault".equals(norm)) norm = "rifleman";
        if ("engineer".equals(norm)) norm = "sapper";

        MerchantConfig.ClassRigDef def = mCfg.classRig(norm);
        if (def == null) {
            return new CoreCampaignManager.ActionResult(false, "未知職業：" + rawClassId + "（可用：" + String.join("/", mCfg.classes().keySet()) + "）");
        }

        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) {
            return new CoreCampaignManager.ActionResult(false, "目前階段無法切換職業背架。");
        }
        if (DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "重傷倒地期間無法切換職業背架。");
        }
        if (com.starfall.bastion.logistics.PhysicalCargoCarryService.isCarryingCrate(data, sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法切換職業背架，請先放下貨箱！");
        }
        CompanionAndMerchantStore.PlayerClassRecord rec = data.getCompanionStore().getOrCreatePlayerClass(sp.getUUID());
        long now = sp.level().getGameTime();
        long cdTicks = mCfg.classSwitchCooldownSeconds() * 20L;
        if (!bypassCooldown && !norm.equals(rec.classId) && (now - rec.lastSwitchGameTime) < cdTicks) {
            long rem = Math.max(1L, (cdTicks - (now - rec.lastSwitchGameTime) + 19L) / 20L);
            return new CoreCampaignManager.ActionResult(false, "職業切換冷卻中（剩餘 " + rem + " 秒）。");
        }

        boolean placedCurios = equipRigInCurios(sp, def.rigItemId());
        boolean changedClass = !norm.equals(rec.classId);
        rec.classId = norm;
        if (changedClass) {
            rec.lastSwitchGameTime = now;
        }
        for (String t : new ArrayList<>(sp.getTags())) {
            if (t.startsWith("starfall_class_")) sp.removeTag(t);
        }
        sp.addTag("starfall_class_" + norm);
        applyClassPassives(sp, def);
        data.setDirty();
        return new CoreCampaignManager.ActionResult(
                true,
                "已切換職業背架為 §e" + def.label() + "§f" + (placedCurios ? "（已掛載至 Curios 兵種槽）" : "（Curios 槽未就緒，已套用被動）")
        );
    }

    public static boolean equipRigInCurios(ServerPlayer sp, String rigItemId) {
        ensureCuriosReflection();
        ResourceLocation rl = ResourceLocation.tryParse(rigItemId);
        Item item = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (item == Items.AIR) return false;

        ItemStack stack = new ItemStack(item, 1);
        if (mCuriosGetInv != null && mCuriosGetStacksHandler != null && mHandlerGetStacks != null && mDynGetSlots != null) {
            try {
                Optional<?> opt = (Optional<?>) mCuriosGetInv.invoke(null, sp);
                if (opt != null && opt.isPresent()) {
                    Object invH = opt.get();
                    Optional<?> optRig = (Optional<?>) mCuriosGetStacksHandler.invoke(invH, CURIOS_CLASS_RIG_SLOT);
                    if (optRig != null && optRig.isPresent()) {
                        Object stacksH = mHandlerGetStacks.invoke(optRig.get());
                        int n = ((Number) mDynGetSlots.invoke(stacksH)).intValue();
                        if (n > 0) {
                            boolean setOk = false;
                            if (mDynSetStack != null) {
                                mDynSetStack.invoke(stacksH, 0, stack);
                                setOk = true;
                            } else if (mCuriosSetEquipped != null) {
                                mCuriosSetEquipped.invoke(invH, CURIOS_CLASS_RIG_SLOT, 0, stack);
                                setOk = true;
                            }
                            if (setOk) {
                                // Clear stray rig copies from inventory ONLY after Curios slot write succeeds
                                Inventory inv = sp.getInventory();
                                for (int i = 0; i < inv.getContainerSize(); i++) {
                                    ItemStack cur = inv.getItem(i);
                                    if (!cur.isEmpty()) {
                                        ResourceLocation k = BuiltInRegistries.ITEM.getKey(cur.getItem());
                                        if (k != null && StarfallRegistry.MOD_ID.equals(k.getNamespace()) && k.getPath().startsWith("rig_")) {
                                            inv.setItem(i, ItemStack.EMPTY);
                                        }
                                    }
                                }
                                return true;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                LOGGER.warn("[StarfallClassRig] equipRigInCurios failed: {}", t.toString());
            }
        }
        return false;
    }

    public static String readEquippedRigItemId(ServerPlayer sp) {
        ensureCuriosReflection();
        if (mCuriosGetInv == null || mCuriosGetStacksHandler == null || mHandlerGetStacks == null || mDynGetSlots == null || mDynGetStack == null) {
            return "";
        }
        try {
            Optional<?> opt = (Optional<?>) mCuriosGetInv.invoke(null, sp);
            if (opt != null && opt.isPresent()) {
                Object invH = opt.get();
                Optional<?> optRig = (Optional<?>) mCuriosGetStacksHandler.invoke(invH, CURIOS_CLASS_RIG_SLOT);
                if (optRig != null && optRig.isPresent()) {
                    Object stacksH = mHandlerGetStacks.invoke(optRig.get());
                    int n = ((Number) mDynGetSlots.invoke(stacksH)).intValue();
                    if (n > 0) {
                        ItemStack st = (ItemStack) mDynGetStack.invoke(stacksH, 0);
                        if (st != null && !st.isEmpty()) {
                            ResourceLocation k = BuiltInRegistries.ITEM.getKey(st.getItem());
                            return k == null ? "" : k.toString();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    public static void applyClassPassives(ServerPlayer sp, MerchantConfig.ClassRigDef def) {
        if (sp == null || def == null) return;
        setModifier(sp.getAttribute(Attributes.MOVEMENT_SPEED), MOD_SPEED, def.speedBonus(), AttributeModifier.Operation.ADD_MULTIPLIED_BASE);
        setModifier(sp.getAttribute(Attributes.ARMOR), MOD_ARMOR, def.armorBonus(), AttributeModifier.Operation.ADD_VALUE);
        setModifier(sp.getAttribute(Attributes.KNOCKBACK_RESISTANCE), MOD_KB, def.knockbackResistance(), AttributeModifier.Operation.ADD_VALUE);

        if (def.hasteAmplifier() >= 0) {
            sp.addEffect(new MobEffectInstance(MobEffects.DIG_SPEED, 140, def.hasteAmplifier(), true, false, true));
        } else {
            sp.removeEffect(MobEffects.DIG_SPEED);
        }
    }

    private static void setModifier(AttributeInstance inst, ResourceLocation id, double amount, AttributeModifier.Operation op) {
        if (inst == null) return;
        inst.removeModifier(id);
        if (Math.abs(amount) > 1e-6) {
            inst.addPermanentModifier(new AttributeModifier(id, amount, op));
        }
    }

    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        reapplyOnPlayerSync(sp);
    }

    public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        reapplyOnPlayerSync(sp);
    }

    public static void syncPlayerClass(ServerPlayer sp, CampaignSavedData data) {
        if (sp == null || sp.getServer() == null) return;
        String cid = getCurrentClassId(sp);
        MerchantConfig.ClassRigDef def = StarfallConfig.get().merchants().classRig(cid);
        if (def == null) {
            String fallback = StarfallConfig.get().merchants().classes().keySet().stream().findFirst().orElse("");
            if (!fallback.isEmpty()) {
                cid = fallback;
                data.getCompanionStore().getOrCreatePlayerClass(sp.getUUID()).classId = cid;
                data.setDirty();
                def = StarfallConfig.get().merchants().classRig(cid);
            }
        }
        for (String t : new ArrayList<>(sp.getTags())) {
            if (t.startsWith("starfall_class_")) sp.removeTag(t);
        }
        if (def != null) {
            sp.addTag("starfall_class_" + cid);
            equipRigInCurios(sp, def.rigItemId());
            applyClassPassives(sp, def);
        } else {
            // Clear stale permanent modifiers if all classes removed via config reload
            setModifier(sp.getAttribute(Attributes.MOVEMENT_SPEED), MOD_SPEED, 0.0, AttributeModifier.Operation.ADD_MULTIPLIED_BASE);
            setModifier(sp.getAttribute(Attributes.ARMOR), MOD_ARMOR, 0.0, AttributeModifier.Operation.ADD_VALUE);
            setModifier(sp.getAttribute(Attributes.KNOCKBACK_RESISTANCE), MOD_KB, 0.0, AttributeModifier.Operation.ADD_VALUE);
        }
    }

    private static void reapplyOnPlayerSync(ServerPlayer sp) {
        if (sp == null || sp.getServer() == null) return;
        syncPlayerClass(sp, CampaignSavedData.get(sp.getServer().overworld()));
    }

    public static void tickActivePassives(ServerPlayer sp) {
        if (sp == null) return;
        String cid = getCurrentClassId(sp);
        MerchantConfig.ClassRigDef def = StarfallConfig.get().merchants().classRig(cid);
        if (def != null && def.hasteAmplifier() >= 0) {
            sp.addEffect(new MobEffectInstance(MobEffects.DIG_SPEED, 140, def.hasteAmplifier(), true, false, true));
        }
    }

    public static void onLivingDamagePre(LivingDamageEvent.Pre event) {
        // 1. Blast damage mitigation for players wearing AT / Sapper / Heavy class rigs
        if (event.getEntity() instanceof ServerPlayer victim && !victim.level().isClientSide()) {
            DamageSource src = event.getSource();
            if (src.is(DamageTypeTags.IS_EXPLOSION)) {
                MerchantConfig.ClassRigDef def = StarfallConfig.get().merchants().classRig(getCurrentClassId(victim));
                if (def != null && Math.abs(def.blastDamageMult() - 1.0) > 1e-4) {
                    event.setNewDamage((float) (event.getNewDamage() * def.blastDamageMult()));
                }
            }
        }
        // 2. Ranged damage bonus vs hostiles for Rifleman / Marksman class rigs
        Entity attacker = event.getSource().getEntity();
        Entity direct = event.getSource().getDirectEntity();
        if (attacker instanceof ServerPlayer shooter && direct instanceof Projectile && event.getEntity() instanceof LivingEntity target) {
            if (!(target instanceof ServerPlayer) && !CompanionAiService.isFriendlyEntity(target)) {
                MerchantConfig.ClassRigDef def = StarfallConfig.get().merchants().classRig(getCurrentClassId(shooter));
                if (def != null && def.rangedHostileDamageMult() > 1.0 + 1e-4) {
                    event.setNewDamage((float) (event.getNewDamage() * def.rangedHostileDamageMult()));
                }
            }
        }
    }

    // --- Smart Delta Ammo / Plate / Medkit Refill (Personal Credits Only) ---

    public record RefillOutcome(boolean ok, String message, long creditsCharged, int ammoDelivered, int platesDelivered, int medkitsDelivered) {}

    public static RefillOutcome executeSmartRefill(ServerPlayer sp) {
        if (sp == null || sp.getServer() == null) {
            return new RefillOutcome(false, "僅玩家可使用智慧補彈。", 0, 0, 0, 0);
        }
        MerchantConfig.SmartRefillConfig srCfg = StarfallConfig.get().merchants().smartRefill();
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) {
            return new RefillOutcome(false, "目前階段無法使用智慧補彈。", 0, 0, 0, 0);
        }
        if (DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) {
            return new RefillOutcome(false, "重傷倒地期間無法使用智慧補彈。", 0, 0, 0, 0);
        }
        if (com.starfall.bastion.logistics.PhysicalCargoCarryService.isCarryingCrate(data, sp.getUUID())) {
            return new RefillOutcome(false, "雙手搬運重箱期間無法執行智慧補彈，請先放下貨箱！", 0, 0, 0, 0);
        }
        Inventory inv = sp.getInventory();

        Set<String> gunAmmoIds = new LinkedHashSet<>();
        Map<String, Integer> ownedAmmoTotal = new LinkedHashMap<>();
        Map<String, Integer> mainInvAmmoHeadroom = new LinkedHashMap<>();
        int ownedPlatesTotal = 0;
        int mainInvPlateHeadroom = 0;
        int ownedMedkitsTotal = 0;
        int mainInvMedkitHeadroom = 0;
        int freeSlots = 0;

        Item plateItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:armor_plate"));
        Item medItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("superbwarfare:medical_kit"));
        int plateMaxStack = plateItem == Items.AIR ? 64 : Math.max(1, plateItem.getDefaultMaxStackSize());
        int medkitMaxStack = medItem == Items.AIR ? 16 : Math.max(1, medItem.getDefaultMaxStackSize());

        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getItem(i);
            if (st.isEmpty()) {
                freeSlots++;
                continue;
            }
            inspectStack(st, gunAmmoIds, ownedAmmoTotal);
            IAmmo ia = IAmmo.getIAmmoOrNull(st);
            if (ia != null && ia.getAmmoId(st) != null) {
                String aid = ia.getAmmoId(st).toString().toLowerCase(Locale.ROOT);
                int resolvedMax = resolveAmmoMaxStack(aid);
                // Only count headroom when stack's maxStackSize matches what createTaczAmmoStack produces (ensures MC 1.21.1 merge!)
                int stMax = Math.max(1, st.getMaxStackSize());
                if (stMax == resolvedMax && st.getCount() < resolvedMax) {
                    mainInvAmmoHeadroom.merge(aid, resolvedMax - st.getCount(), Integer::sum);
                }
            }
            ResourceLocation k = BuiltInRegistries.ITEM.getKey(st.getItem());
            if (k != null) {
                String id = k.toString();
                if ("superbwarfare:armor_plate".equals(id)) {
                    ownedPlatesTotal += st.getCount();
                    int ms = Math.max(1, st.getMaxStackSize());
                    if (st.getCount() < ms) mainInvPlateHeadroom += (ms - st.getCount());
                } else if ("superbwarfare:medical_kit".equals(id)) {
                    ownedMedkitsTotal += st.getCount();
                    int ms = Math.max(1, st.getMaxStackSize());
                    if (st.getCount() < ms) mainInvMedkitHeadroom += (ms - st.getCount());
                }
            }
        }
        ItemStack off = sp.getOffhandItem();
        if (!off.isEmpty()) {
            inspectStack(off, gunAmmoIds, ownedAmmoTotal);
            ResourceLocation k = BuiltInRegistries.ITEM.getKey(off.getItem());
            if (k != null) {
                String id = k.toString();
                if ("superbwarfare:armor_plate".equals(id)) ownedPlatesTotal += off.getCount();
                else if ("superbwarfare:medical_kit".equals(id)) ownedMedkitsTotal += off.getCount();
            }
        }

        Map<String, Integer> ammoMaxStacks = new LinkedHashMap<>();
        for (String aid : gunAmmoIds) {
            ammoMaxStacks.put(aid, resolveAmmoMaxStack(aid));
        }
        CompanionTacticsLogic.SmartRefillPlan plan = CompanionTacticsLogic.computeSmartRefillPlanWithHeadroom(
                srCfg, gunAmmoIds, ownedAmmoTotal, ownedPlatesTotal, ownedMedkitsTotal,
                ammoMaxStacks, mainInvAmmoHeadroom, mainInvPlateHeadroom, mainInvMedkitHeadroom,
                plateMaxStack, medkitMaxStack
        );
        if (plan.isEmpty()) {
            return new RefillOutcome(true, "所有彈藥、防彈插板與醫療包皆已滿額（花費 0 信用幣）。", 0, 0, 0, 0);
        }
        if (freeSlots < plan.requiredNewSlots()) {
            return new RefillOutcome(false, "背包空間不足（需要至少 " + plan.requiredNewSlots() + " 個空位，目前 " + freeSlots + "）。", 0, 0, 0, 0);
        }

        long personalBal = data.getLedger().getCredits(sp.getUUID());
        if (personalBal < plan.totalCreditsCost()) {
            return new RefillOutcome(false,
                    "個人信用幣不足（智慧補彈僅扣個人帳戶）：需要 " + plan.totalCreditsCost() + "，持有 " + personalBal,
                    0, 0, 0, 0);
        }
        if (!data.getLedger().spendCredits(sp.getUUID(), plan.totalCreditsCost())) {
            return new RefillOutcome(false, "扣款失敗，請重試。", 0, 0, 0, 0);
        }

        // Snapshot full player inventory verbatim so partial-insert rollback (incl. offhand) can NEVER dupe items
        ListTag invBackup = new ListTag();
        sp.getInventory().save(invBackup);

        int ammoSum = 0;
        int platesSum = 0;
        int medkitsSum = 0;
        boolean deliverOk = true;
        for (CompanionTacticsLogic.RefillLine line : plan.lines()) {
            if ("ammo".equals(line.kind())) {
                int rem = line.missingCount();
                int maxStack = resolveAmmoMaxStack(line.ammoId());
                while (rem > 0) {
                    int batch = Math.min(rem, maxStack);
                    ItemStack st = createTaczAmmoStack(line.ammoId(), batch);
                    if (st.isEmpty() || !addToInventoryStrict(sp, st)) {
                        deliverOk = false;
                        break;
                    }
                    ammoSum += batch;
                    rem -= batch;
                }
            } else {
                Item item = BuiltInRegistries.ITEM.get(ResourceLocation.parse(line.itemId()));
                if (item == Items.AIR) {
                    deliverOk = false;
                } else {
                    int rem = line.missingCount();
                    int maxStack = Math.max(1, item.getDefaultMaxStackSize());
                    while (rem > 0) {
                        int batch = Math.min(rem, maxStack);
                        ItemStack st = new ItemStack(item, batch);
                        if (!addToInventoryStrict(sp, st)) {
                            deliverOk = false;
                            break;
                        }
                        if ("plate".equals(line.kind())) platesSum += batch;
                        else medkitsSum += batch;
                        rem -= batch;
                    }
                }
            }
            if (!deliverOk) break;
        }

        if (!deliverOk) {
            sp.getInventory().load(invBackup);
            data.getLedger().grantCredits(sp.getUUID(), plan.totalCreditsCost());
            sp.getInventory().setChanged();
            if (sp.inventoryMenu != null) sp.inventoryMenu.broadcastChanges();
            return new RefillOutcome(false, "背包空間不足以容納完整補給，已全額退回信用幣。", 0, 0, 0, 0);
        }

        sp.getInventory().setChanged();
        if (sp.inventoryMenu != null) sp.inventoryMenu.broadcastChanges();
        data.setDirty();
        return new RefillOutcome(true,
                String.format("智慧補彈完成！扣除個人信用幣 %d（補彈 %d 發、插板 %d 片、醫療包 %d 個）。",
                        plan.totalCreditsCost(), ammoSum, platesSum, medkitsSum),
                plan.totalCreditsCost(), ammoSum, platesSum, medkitsSum);
    }

    private static void inspectStack(ItemStack st, Set<String> gunAmmoIds, Map<String, Integer> ownedAmmo) {
        if (st == null || st.isEmpty()) return;
        IGun ig = IGun.getIGunOrNull(st);
        if (ig != null) {
            ResourceLocation gid = ig.getGunId(st);
            if (gid != null) {
                String ammo = resolveAmmoIdForGun(gid);
                if (!ammo.isEmpty()) gunAmmoIds.add(ammo);
            }
            return;
        }
        IAmmo ia = IAmmo.getIAmmoOrNull(st);
        if (ia != null) {
            ResourceLocation aid = ia.getAmmoId(st);
            if (aid != null) {
                String key = aid.toString().toLowerCase(Locale.ROOT);
                ownedAmmo.merge(key, st.getCount(), Integer::sum);
            }
            return;
        }
        // Fallback check via CUSTOM_DATA for synthetic/command-spawned TaCZ items
        CustomData cd = st.get(DataComponents.CUSTOM_DATA);
        if (cd != null) {
            CompoundTag tag = cd.copyTag();
            ResourceLocation k = BuiltInRegistries.ITEM.getKey(st.getItem());
            String path = k != null ? k.getPath() : "";
            if (tag.contains("GunId") && path.contains("gun")) {
                ResourceLocation gid = ResourceLocation.tryParse(tag.getString("GunId"));
                if (gid != null) {
                    String ammo = resolveAmmoIdForGun(gid);
                    if (!ammo.isEmpty()) gunAmmoIds.add(ammo);
                }
            } else if (tag.contains("AmmoId") && path.contains("ammo")) {
                String aid = tag.getString("AmmoId").trim().toLowerCase(Locale.ROOT);
                if (!aid.isEmpty()) ownedAmmo.merge(aid, st.getCount(), Integer::sum);
            }
        }
    }

    public static String resolveAmmoIdForGun(ResourceLocation gunId) {
        if (gunId == null) return "";
        try {
            Optional<CommonGunIndex> opt = TimelessAPI.getCommonGunIndex(gunId);
            if (opt.isPresent() && opt.get().getGunData() != null && opt.get().getGunData().getAmmoId() != null) {
                return opt.get().getGunData().getAmmoId().toString().toLowerCase(Locale.ROOT);
            }
        } catch (Throwable ignored) {
        }
        return FALLBACK_GUN_AMMO.getOrDefault(gunId.toString().toLowerCase(Locale.ROOT), "");
    }

    public static int resolveAmmoMaxStack(String ammoId) {
        if (ammoId != null && !ammoId.isBlank()) {
            try {
                ResourceLocation rl = ResourceLocation.tryParse(ammoId.trim().toLowerCase(Locale.ROOT));
                if (rl != null) {
                    Optional<CommonAmmoIndex> idx = TimelessAPI.getCommonAmmoIndex(rl);
                    if (idx.isPresent() && idx.get().getStackSize() > 0) {
                        return idx.get().getStackSize();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return CompanionTacticsLogic.defaultAmmoMaxStack(ammoId);
    }

    public static ItemStack createTaczAmmoStack(String ammoId, int count) {
        ResourceLocation aid = ResourceLocation.tryParse(ammoId);
        if (aid == null) return ItemStack.EMPTY;
        int maxStack = resolveAmmoMaxStack(ammoId);
        int clamped = Math.max(1, Math.min(maxStack, count));
        try {
            ItemStack built = AmmoItemBuilder.create().setId(aid).setCount(clamped).build();
            if (!built.isEmpty()) {
                int builtMax = Math.max(1, built.getMaxStackSize());
                if (builtMax != maxStack) {
                    built.set(DataComponents.MAX_STACK_SIZE, maxStack);
                }
                return built;
            }
        } catch (Throwable ignored) {
        }
        Item ammoItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("tacz:ammo"));
        if (ammoItem == Items.AIR) return ItemStack.EMPTY;
        ItemStack st = new ItemStack(ammoItem, clamped);
        st.set(DataComponents.MAX_STACK_SIZE, maxStack);
        CompoundTag tag = new CompoundTag();
        tag.putString("AmmoId", ammoId);
        st.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return st;
    }

    public static boolean addToInventoryStrict(ServerPlayer sp, ItemStack stack) {
        ItemStack copy = stack.copy();
        boolean ok = sp.getInventory().add(copy);
        return ok && copy.isEmpty();
    }
}
