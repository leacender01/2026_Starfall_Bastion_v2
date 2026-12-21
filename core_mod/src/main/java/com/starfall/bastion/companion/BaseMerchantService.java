package com.starfall.bastion.companion;

import com.atsuishio.superbwarfare.item.container.ContainerBlockItem;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.core.RecipeFilterService;
import com.starfall.bastion.core.RulePredicates;
import com.starfall.bastion.logistics.ConvoyRoadGraph;
import com.starfall.bastion.logistics.PhysicalCargoCarryService;
import com.starfall.bastion.logistics.PlayerFleetService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Five base specialist merchant NPCs anchored safely outside HQ internal roads:
 * - Invulnerable, anti-knockback / snap-back if pushed, zero loot drops, blocks EasyNPC UI
 * - Clickable chat menu (ClickEvent) linking directly to /starfall shop|guard|class
 * - Atomic 3-resource billing (personal-only vs team_split + physical alloy + team tech cores)
 */
public final class BaseMerchantService {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallMerchant");
    public static final String TAG_MERCHANT = "starfall_merchant";
    public static final String TAG_MERCHANT_SPAWNING = "starfall_merchant_spawning";
    public static final String TAG_MERCHANT_PREFIX = "starfall_merchant_id_";
    public static final String TAG_FRIENDLY = "starfall_friendly_defender";
    private static final Map<UUID, Long> LAST_MERCHANT_INTERACT_TICK = new HashMap<>();

    private BaseMerchantService() {}

    public static void resetRuntime() {
        LAST_MERCHANT_INTERACT_TICK.clear();
    }

    public static boolean isMerchantEntity(Entity e) {
        return e != null && e.getTags().contains(TAG_MERCHANT);
    }

    public static String extractMerchantId(Entity e) {
        if (e == null) return null;
        for (String t : e.getTags()) {
            if (t.startsWith(TAG_MERCHANT_PREFIX)) {
                return t.substring(TAG_MERCHANT_PREFIX.length());
            }
        }
        return null;
    }

    /** Fast periodic maintenance: skips road-graph rebuild and getAllEntities() when all configured merchants are alive and bound. */
    public static void ensureAllMerchantsFast(ServerLevel ow, CampaignSavedData data) {
        if (ow == null || data == null) return;
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) return;
        MerchantConfig cfg = StarfallConfig.get().merchants();
        CompanionAndMerchantStore store = data.getCompanionStore();
        boolean allPresent = true;
        for (MerchantConfig.MerchantDef mDef : cfg.merchants().values()) {
            CompanionAndMerchantStore.MerchantRecord rec = store.getMerchant(mDef.merchantId());
            if (rec == null) {
                allPresent = false;
                break;
            }
            if (findMerchantEntity(ow, rec) != null) continue;
            long ck = ChunkPos.asLong(BlockPos.containing(rec.anchorX, rec.anchorY, rec.anchorZ));
            if (rec.entityUuid == null || rec.entityUuid.isBlank() || ow.areEntitiesLoaded(ck)) {
                allPresent = false;
                break;
            }
        }
        if (!allPresent) {
            ensureAllMerchants(ow, data);
        }
    }

    public static void ensureAllMerchants(ServerLevel ow, CampaignSavedData data) {
        if (ow == null || data == null) return;
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) return;

        MerchantConfig cfg = StarfallConfig.get().merchants();
        CompanionAndMerchantStore store = data.getCompanionStore();
        ConvoyRoadGraph graph = SupplyConvoyManager.getRoadGraph(data);
        Set<Long> blockedRoadCells = graph != null ? graph.collectHqRoadCells2m() : Set.of();

        // Purge any orphaned duplicate merchant entities already in loaded chunks
        for (Entity e : ow.getAllEntities()) {
            if (!isMerchantEntity(e)) continue;
            String mid = extractMerchantId(e);
            if (mid == null || cfg.merchant(mid) == null) {
                e.discard();
                continue;
            }
            CompanionAndMerchantStore.MerchantRecord rec = store.getMerchant(mid);
            if (rec != null && !rec.entityUuid.isBlank() && !rec.entityUuid.equalsIgnoreCase(e.getUUID().toString())) {
                e.discard();
            }
        }

        boolean changed = false;
        for (MerchantConfig.MerchantDef mDef : cfg.merchants().values()) {
            StructureRegistry.StructureEntry slot = reg.findBySlot(mDef.slotId());
            if (slot == null) continue;

            CompanionAndMerchantStore.MerchantRecord rec = store.getMerchant(mDef.merchantId());
            if (rec == null) {
                rec = new CompanionAndMerchantStore.MerchantRecord(mDef.merchantId(), mDef.slotId());
                store.putMerchant(rec);
                changed = true;
            }
            BlueprintManifest.TemplateDef tpl = BlueprintManifest.get().templates().get(slot.blueprintId());
            int groundY = tpl != null ? tpl.groundY() : 0;
            CompanionTacticsLogic.SafeAnchor safe = CompanionTacticsLogic.computeMerchantSafeAnchor(slot, blockedRoadCells, hqs.baseY(), reg, groundY);
            double worldY = safe.y();
            BlockPos probeBase = new BlockPos(safe.x(), safe.y(), safe.z());
            boolean chunkLoaded = ow.isLoaded(probeBase);
            if (chunkLoaded) {
                int minY = Math.max(StarfallConfig.get().buildings().minCutY(), hqs.baseY() - 6);
                int maxY = Math.min(ow.getMaxBuildHeight() - 2, Math.max(safe.y() + 6, hqs.baseY() + 8));
                boolean foundStand = false;
                for (int dy = 0; dy <= (maxY - minY); dy++) {
                    for (int sign : (dy == 0 ? new int[]{0} : new int[]{1, -1})) {
                        int ty = safe.y() + dy * sign;
                        if (ty < minY || ty > maxY) continue;
                        BlockPos feet = new BlockPos(safe.x(), ty, safe.z());
                        if (ow.getBlockState(feet.below()).isSolid()
                                && !ow.getBlockState(feet).isSolid()
                                && !ow.getBlockState(feet.above()).isSolid()
                                && ow.getFluidState(feet).isEmpty()
                                && ow.getFluidState(feet.above()).isEmpty()) {
                            worldY = ty;
                            foundStand = true;
                            break;
                        }
                    }
                    if (foundStand) break;
                }
            }
            boolean xzChanged = Math.abs(rec.anchorX - (safe.x() + 0.5)) > 0.5 || Math.abs(rec.anchorZ - (safe.z() + 0.5)) > 0.5;
            if (xzChanged || rec.anchorY <= 0.0 || (chunkLoaded && Math.abs(rec.anchorY - worldY) > 1.0)) {
                rec.anchorX = safe.x() + 0.5;
                rec.anchorY = (chunkLoaded || rec.anchorY <= 0.0 || xzChanged) ? worldY : rec.anchorY;
                rec.anchorZ = safe.z() + 0.5;
                rec.yaw = safe.yaw();
                rec.slotId = mDef.slotId();
                changed = true;
            }

            Entity existing = findMerchantEntity(ow, rec);
            if (existing != null) {
                enforceMerchantImmunity(ow, existing, mDef, rec, cfg.merchantSnapBackRadius());
                continue;
            }

            long chunkKey = ChunkPos.asLong(BlockPos.containing(rec.anchorX, rec.anchorY, rec.anchorZ));
            if (!ow.areEntitiesLoaded(chunkKey)) continue;

            // Check if a matching tagged entity is loaded at world (rebind without duplicating)
            Entity rebound = null;
            for (Entity e : ow.getAllEntities()) {
                if (isMerchantEntity(e) && mDef.merchantId().equalsIgnoreCase(extractMerchantId(e)) && e.isAlive()) {
                    rebound = e;
                    break;
                }
            }
            if (rebound != null) {
                rec.entityUuid = rebound.getUUID().toString();
                enforceMerchantImmunity(ow, rebound, mDef, rec, cfg.merchantSnapBackRadius());
                changed = true;
                continue;
            }

            Entity spawned = spawnMerchantNpc(ow, mDef, rec);
            if (spawned != null) {
                rec.entityUuid = spawned.getUUID().toString();
                rec.active = true;
                changed = true;
            }
        }
        if (changed) data.setDirty();
    }

    public static void tickMerchants(ServerLevel ow, CampaignSavedData data) {
        if (ow == null || data == null) return;
        MerchantConfig cfg = StarfallConfig.get().merchants();
        CompanionAndMerchantStore store = data.getCompanionStore();
        for (CompanionAndMerchantStore.MerchantRecord rec : store.allMerchants()) {
            MerchantConfig.MerchantDef mDef = cfg.merchant(rec.merchantId);
            if (mDef == null) continue;
            Entity ent = findMerchantEntity(ow, rec);
            if (ent == null) continue;
            enforceMerchantImmunity(ow, ent, mDef, rec, cfg.merchantSnapBackRadius());
        }
    }

    private static Entity spawnMerchantNpc(ServerLevel ow, MerchantConfig.MerchantDef mDef, CompanionAndMerchantStore.MerchantRecord rec) {
        EntityType<?> npcType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("easy_npc:humanoid"));
        if (npcType == EntityType.PIG) {
            npcType = EntityType.VILLAGER;
        }
        Entity npc = npcType.create(ow, null, BlockPos.containing(rec.anchorX, rec.anchorY, rec.anchorZ), MobSpawnType.EVENT, true, false);
        if (npc == null) return null;
        npc.moveTo(rec.anchorX, rec.anchorY, rec.anchorZ, rec.yaw, 0.0f);
        npc.setInvulnerable(true);
        npc.setNoGravity(false);
        npc.setCustomName(Component.literal("§6[" + mDef.label() + "]"));
        npc.setCustomNameVisible(true);
        npc.addTag(TAG_MERCHANT);
        npc.addTag(TAG_MERCHANT_SPAWNING);
        npc.addTag(TAG_MERCHANT_PREFIX + mDef.merchantId());
        npc.addTag(TAG_FRIENDLY);
        if (npc instanceof Mob mob) {
            mob.setPersistenceRequired();
            mob.setNoAi(true);
            NpcCombatNormalizer.applyImmortalService(mob);
        }
        CompanionAiService.assignAllyTeam(ow, npc);
        try {
            if (!ow.addFreshEntity(npc)) {
                return null;
            }
        } finally {
            npc.removeTag(TAG_MERCHANT_SPAWNING);
        }
        LOGGER.info("[StarfallMerchant] Spawned {} at ({}, {}, {})", mDef.merchantId(), rec.anchorX, rec.anchorY, rec.anchorZ);
        return npc;
    }

    private static void enforceMerchantImmunity(ServerLevel ow, Entity ent, MerchantConfig.MerchantDef mDef, CompanionAndMerchantStore.MerchantRecord rec, double snapRadius) {
        ent.setInvulnerable(true);
        if (ent instanceof LivingEntity le && le.getHealth() < le.getMaxHealth()) {
            le.setHealth(le.getMaxHealth());
        }
        if (ent instanceof Mob mob) {
            mob.setNoAi(true);
            mob.setPersistenceRequired();
            mob.getNavigation().stop();
            NpcCombatNormalizer.applyImmortalService(mob);
        }
        double distSq = ent.distanceToSqr(rec.anchorX, rec.anchorY, rec.anchorZ);
        if (distSq > snapRadius * snapRadius) {
            ent.teleportTo(rec.anchorX, rec.anchorY, rec.anchorZ);
            ent.setDeltaMovement(Vec3.ZERO);
            ent.setYRot(rec.yaw);
        }
        ent.setDeltaMovement(0.0, Math.min(0.0, ent.getDeltaMovement().y), 0.0);
        CompanionAiService.assignAllyTeam(ow, ent);
    }

    private static Entity findMerchantEntity(ServerLevel ow, CompanionAndMerchantStore.MerchantRecord rec) {
        if (rec == null || rec.entityUuid == null || rec.entityUuid.isBlank()) return null;
        try {
            Entity e = ow.getEntity(UUID.fromString(rec.entityUuid));
            if (e != null && e.isAlive()) return e;
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    // --- Event Guards: Invulnerable, Zero Drops, Block EasyNPC UI, Print ClickEvent Menu ---

    public static void onAttackEntity(AttackEntityEvent event) {
        if (isMerchantEntity(event.getTarget())) {
            event.setCanceled(true);
        }
    }

    public static void onLivingDamagePre(LivingDamageEvent.Pre event) {
        if (isMerchantEntity(event.getEntity())) {
            event.setNewDamage(0.0f);
        }
    }

    public static void onLivingDrops(LivingDropsEvent event) {
        if (isMerchantEntity(event.getEntity())) {
            event.getDrops().clear();
            event.setCanceled(true);
        }
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (!isMerchantEntity(event.getTarget())) return;
        // ALWAYS block EasyNPC config/dialog UI on both client & server!
        event.setCancellationResult(InteractionResult.CONSUME);
        event.setCanceled(true);
        if (event.getLevel().isClientSide()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        handleMerchantInteract(sp, event.getTarget(), event.getHand());
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!isMerchantEntity(event.getTarget())) return;
        event.setCancellationResult(InteractionResult.CONSUME);
        event.setCanceled(true);
        if (event.getLevel().isClientSide()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        handleMerchantInteract(sp, event.getTarget(), event.getHand());
    }

    private static void handleMerchantInteract(ServerPlayer sp, Entity target, InteractionHand hand) {
        long now = sp.getServer().overworld().getGameTime();
        Long prev = LAST_MERCHANT_INTERACT_TICK.get(sp.getUUID());
        if (prev != null && prev == now) return;

        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        // Check downed self-revive injector on EITHER hand (including OFF_HAND when MAIN_HAND fires first!)
        if (data.getDownedLogic().isDowned(sp.getUUID())) {
            ItemStack held = sp.getItemInHand(hand);
            if (held.is(com.starfall.bastion.registry.StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                LAST_MERCHANT_INTERACT_TICK.put(sp.getUUID(), now);
                DownedAndRelicManager.tryUseSelfReviveInjector(sp, held);
            } else if (hand == InteractionHand.MAIN_HAND
                    && sp.getOffhandItem().is(com.starfall.bastion.registry.StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                LAST_MERCHANT_INTERACT_TICK.put(sp.getUUID(), now);
                DownedAndRelicManager.tryUseSelfReviveInjector(sp, sp.getOffhandItem());
            }
            return;
        }
        if (hand != InteractionHand.MAIN_HAND) return;
        String mid = extractMerchantId(target);
        if (mid != null) {
            LAST_MERCHANT_INTERACT_TICK.put(sp.getUUID(), now);
            sendClickableMerchantMenu(sp, mid);
        }
    }

    public static void sendClickableMerchantMenu(ServerPlayer sp, String merchantId) {
        MerchantConfig cfg = StarfallConfig.get().merchants();
        MerchantConfig.MerchantDef mDef = cfg.merchant(merchantId);
        if (mDef == null) {
            sp.sendSystemMessage(Component.literal("§c未知商人：" + merchantId));
            return;
        }
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        StructureRegistry.StructureEntry slot = data.getStructureRegistry().findBySlot(mDef.slotId());
        int slotTier = slot != null ? slot.tier() : 0;

        sp.sendSystemMessage(Component.literal("§6========== [" + mDef.label() + "] (設施階級 T" + slotTier + ") =========="));
        if ("barracks_officer".equals(mDef.merchantId())) {
            CompanionConfig cCfg = StarfallConfig.get().companions();
            int cur = data.getCompanionStore().countAliveByOwner(sp.getUUID());
            int cap = cCfg.perPlayerCap(slotTier);
            sp.sendSystemMessage(Component.literal("§7個人隨從編制：§e" + cur + "/" + cap + " §7名（招募僅扣個人信用幣＋背包精煉合金）"));
            for (CompanionConfig.RoleDef r : cCfg.roles().values()) {
                String line = String.format("§f- %s §7[%d 信用幣%s] ",
                        r.label(), r.creditsCost(), r.alloyCost() > 0 ? " + " + r.alloyCost() + " 合金" : "");
                MutableComponent btn = Component.literal("§a[點擊招募]").setStyle(Style.EMPTY.withClickEvent(
                        new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall guard hire " + r.roleId())));
                sp.sendSystemMessage(Component.literal(line).append(btn));
            }
            MutableComponent recallBtn = Component.literal("§b[緊急召回]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall guard recall")));
            MutableComponent statusBtn = Component.literal(" §e[查看編制]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall guard status")));
            sp.sendSystemMessage(recallBtn.append(statusBtn));
            sp.sendSystemMessage(Component.literal("§6--- 兵營常備團戰小隊 & 裝甲矛頭 ---"));
            MutableComponent sqDef = Component.literal("§a[守四門]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall squad order defend_hq")));
            MutableComponent sqHold = Component.literal(" §b[協防友哨]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall squad order hold_outposts")));
            MutableComponent sqSp = Component.literal(" §6[釋放裝甲矛頭]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall squad spearhead")));
            MutableComponent sqBoost = Component.literal(" §e[加速充能]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall squad boost_spearhead")));
            sp.sendSystemMessage(sqDef.append(sqHold).append(sqSp).append(sqBoost));
            sp.sendSystemMessage(Component.literal("§6--- 白日 HVT 高價值合約（分階獨立冷卻）---"));
            MutableComponent ct1 = Component.literal("§a[T1 斬首]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall contract accept t1")));
            MutableComponent ct2 = Component.literal(" §e[T2 干擾塔]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall contract accept t2")));
            MutableComponent ct3 = Component.literal(" §6[T3 裝甲攔截]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall contract accept t3")));
            MutableComponent ctAb = Component.literal(" §c[放棄合約]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall contract abandon")));
            sp.sendSystemMessage(ct1.append(ct2).append(ct3).append(ctAb));
            return;
        }

        if ("gunsmith".equals(mDef.merchantId())) {
            MutableComponent refillBtn = Component.literal("§a[一鍵智慧補彈／補板]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall shop refill")));
            MutableComponent classBtn = Component.literal(" §b[切換職業背架]").setStyle(Style.EMPTY.withClickEvent(
                    new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall class list")));
            sp.sendSystemMessage(refillBtn.append(classBtn));
        } else if ("medic_officer".equals(mDef.merchantId())) {
            MutableComponent healBtn = Component.literal("§a[基地治療＆解異常 (" + cfg.medbayHealCreditsCost() + " 個人幣)]")
                    .setStyle(Style.EMPTY.withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall shop heal")));
            sp.sendSystemMessage(healBtn);
        }

        for (MerchantConfig.OfferDef o : mDef.offers()) {
            boolean locked = slotTier < o.minSlotTier();
            String price = o.creditsCost() + " 幣" + (o.isTeamSplit() ? "(公庫可補)" : "(僅個人)")
                    + (o.alloyCost() > 0 ? " + " + o.alloyCost() + " 合金" : "")
                    + (o.techCoresCost() > 0 ? " + " + o.techCoresCost() + " 核心" : "");
            MutableComponent row = Component.literal((locked ? "§8" : "§f") + "- " + o.label() + " §7[" + price + "] ");
            if (locked) {
                row.append(Component.literal("§c[需 T" + o.minSlotTier() + "]"));
            } else {
                row.append(Component.literal("§a[購買]").setStyle(Style.EMPTY.withClickEvent(
                        new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/starfall shop buy " + mDef.merchantId() + " " + o.offerId()))));
            }
            sp.sendSystemMessage(row);
        }
    }

    // --- Atomic 3-Resource Purchase Execution ---

    public static CoreCampaignManager.ActionResult executeBuy(ServerPlayer sp, String merchantId, String offerId) {
        if (sp == null || sp.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可進行交易。");
        }
        MerchantConfig cfg = StarfallConfig.get().merchants();
        MerchantConfig.MerchantDef mDef = cfg.merchant(merchantId);
        if (mDef == null) {
            return new CoreCampaignManager.ActionResult(false, "未知商人：" + merchantId);
        }
        MerchantConfig.OfferDef offer = mDef.findOffer(offerId);
        if (offer == null) {
            return new CoreCampaignManager.ActionResult(false, "商人 " + mDef.label() + " 無此商品：" + offerId);
        }

        ServerLevel ow = sp.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING) {
            return new CoreCampaignManager.ActionResult(false, "開局定址階段無法進行交易。");
        }
        if (data.getPendingDawnRestoreDay() > 0) {
            return new CoreCampaignManager.ActionResult(false, "黎明回溯進行中，請稍候完成後再交易。");
        }
        if (DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "重傷倒地期間無法進行交易。");
        }
        if (PhysicalCargoCarryService.isCarryingCrate(data, sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法購買物品，請先放下貨箱！");
        }
        StructureRegistry.StructureEntry slot = data.getStructureRegistry().findBySlot(mDef.slotId());
        int slotTier = slot != null ? slot.tier() : 0;
        if (slotTier < offer.minSlotTier()) {
            return new CoreCampaignManager.ActionResult(false, "設施階級不足：需要 " + mDef.slotId() + " T" + offer.minSlotTier() + " 以上（目前 T" + slotTier + "）。");
        }

        // Fixed-wing & banned item guard (respects RecipeFilterService redline)
        ResourceLocation itemRl = ResourceLocation.tryParse(offer.itemId());
        if (itemRl == null) {
            return new CoreCampaignManager.ActionResult(false, "無效的物品 ID：" + offer.itemId());
        }
        if (RulePredicates.isPlayerItemBlocked(itemRl.toString(), StarfallConfig.get().recipeFilters())) {
            return new CoreCampaignManager.ActionResult(false, "該商品受星殞管制條例封鎖禁止購買：" + offer.itemId());
        }
        if (offer.vehicleEntityId() != null && !offer.vehicleEntityId().isBlank()
                && RulePredicates.isPlayerItemBlocked(offer.vehicleEntityId(), StarfallConfig.get().recipeFilters())) {
            return new CoreCampaignManager.ActionResult(false, "該載具受星殞管制條例封鎖禁止購買：" + offer.vehicleEntityId());
        }
        Item item = BuiltInRegistries.ITEM.get(itemRl);
        if (item == Items.AIR) {
            return new CoreCampaignManager.ActionResult(false, "註冊表缺少物品：" + offer.itemId());
        }
        ItemStack deliverStack = buildOfferItemStack(item, offer);
        if (deliverStack.isEmpty()) {
            return new CoreCampaignManager.ActionResult(false, "無法生成商品物品：" + offer.offerId());
        }
        if (RecipeFilterService.isItemBannedForPlayer(deliverStack) || isContainerVehicleBanned(deliverStack)) {
            return new CoreCampaignManager.ActionResult(false, "該商品受星殞管制條例封鎖禁止購買：" + offer.itemId());
        }

        // Phase 3 team-shared player fleet cap check for vehicle purchases (also covers vehicleEntityId even if isVehicle flag misconfigured)
        if (offer.isVehicle() || (offer.vehicleEntityId() != null && !offer.vehicleEntityId().isBlank())) {
            int cap = PlayerFleetService.getTeamFleetCap(data);
            int cur = data.getLogisticsStore().countFleetVehicles();
            if (cur >= cap) {
                return new CoreCampaignManager.ActionResult(false, "全隊共用載具上限已滿 (" + cur + "/" + cap + ")，升級停機坪可擴容。");
            }
        }
        int alloyAvail = countRefinedAlloyIngots(sp);
        CompanionTacticsLogic.BillingResult billed = CompanionTacticsLogic.executeMerchantBilling(
                data.getLedger(),
                sp.getUUID(),
                offer.isTeamSplit(),
                offer.creditsCost(),
                offer.alloyCost(),
                alloyAvail,
                offer.techCoresCost()
        );
        if (!billed.ok()) {
            return new CoreCampaignManager.ActionResult(false, billed.reason());
        }

        // Snapshot full player inventory before mutating so partial-insert rollback can NEVER dupe items
        ListTag invBackup = new ListTag();
        sp.getInventory().save(invBackup);

        // Consume physical alloy ingots AFTER credit/core validation (frees slots before delivering!)
        if (offer.alloyCost() > 0 && !consumeRefinedAlloyIngots(sp, offer.alloyCost())) {
            sp.getInventory().load(invBackup);
            CompanionTacticsLogic.rollbackMerchantBilling(data.getLedger(), sp.getUUID(), billed);
            return new CoreCampaignManager.ActionResult(false, "扣除精煉合金錠失敗，已回滾信用幣與科技核心。");
        }

        // Deliver multi-stack ammo offers or single-stack items strictly (restore verbatim snapshot on failure)
        boolean deliveredAll = true;
        if (offer.ammoId() != null && !offer.ammoId().isBlank()) {
            int rem = Math.max(1, offer.count());
            int maxStack = ClassLoadoutAndRefillService.resolveAmmoMaxStack(offer.ammoId());
            while (rem > 0) {
                int batch = Math.min(rem, maxStack);
                ItemStack batchStack = ClassLoadoutAndRefillService.createTaczAmmoStack(offer.ammoId(), batch);
                if (batchStack.isEmpty() || !ClassLoadoutAndRefillService.addToInventoryStrict(sp, batchStack)) {
                    deliveredAll = false;
                    break;
                }
                rem -= batch;
            }
        } else {
            int maxStack = Math.max(1, deliverStack.getMaxStackSize());
            int rem = Math.max(1, offer.count());
            if (rem <= maxStack || (offer.vehicleEntityId() != null && !offer.vehicleEntityId().isBlank())) {
                deliveredAll = ClassLoadoutAndRefillService.addToInventoryStrict(sp, deliverStack);
            } else {
                while (rem > 0) {
                    int batch = Math.min(rem, maxStack);
                    ItemStack part = deliverStack.copyWithCount(batch);
                    if (!ClassLoadoutAndRefillService.addToInventoryStrict(sp, part)) {
                        deliveredAll = false;
                        break;
                    }
                    rem -= batch;
                }
            }
        }
        if (!deliveredAll) {
            sp.getInventory().load(invBackup);
            CompanionTacticsLogic.rollbackMerchantBilling(data.getLedger(), sp.getUUID(), billed);
            sp.getInventory().setChanged();
            if (sp.inventoryMenu != null) sp.inventoryMenu.broadcastChanges();
            return new CoreCampaignManager.ActionResult(false, "背包空間不足，已全額退回所有資源。");
        }

        sp.getInventory().setChanged();
        if (sp.inventoryMenu != null) sp.inventoryMenu.broadcastChanges();
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true,
                String.format("已購買 §e%s§f（扣個人幣 %d%s%s%s）",
                        offer.label(),
                        billed.personalCreditsPaid(),
                        billed.treasuryCreditsPaid() > 0 ? " + 公庫幣 " + billed.treasuryCreditsPaid() : "",
                        billed.alloyPaid() > 0 ? " + 合金 " + billed.alloyPaid() : "",
                        billed.techCoresPaid() > 0 ? " + 科技核心 " + billed.techCoresPaid() : ""
                ));
    }

    public static boolean isContainerVehicleBanned(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        // Primary: SuperbWarfare ContainerBlockItem stores EntityType / Entity.id in BLOCK_ENTITY_DATA
        CustomData beData = stack.get(DataComponents.BLOCK_ENTITY_DATA);
        if (beData != null && isEntityTagBanned(beData.copyTag())) {
            return true;
        }
        // Fallback: CUSTOM_DATA
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        return cd != null && isEntityTagBanned(cd.copyTag());
    }

    private static boolean isEntityTagBanned(CompoundTag tag) {
        if (tag == null) return false;
        String et = tag.contains("EntityType") ? tag.getString("EntityType") : "";
        if (et.isBlank() && tag.contains("Entity")) {
            et = tag.getCompound("Entity").getString("id");
        }
        return !et.isBlank() && RulePredicates.isPlayerItemBlocked(et, StarfallConfig.get().recipeFilters());
    }

    public static CoreCampaignManager.ActionResult executeMedbayHeal(ServerPlayer sp) {
        if (sp == null || sp.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可接受治療。");
        }
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) {
            return new CoreCampaignManager.ActionResult(false, "目前階段無法接受治療。");
        }
        if (DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "重傷倒地期間無法使用基地治療。");
        }
        if (PhysicalCargoCarryService.isCarryingCrate(data, sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法接受治療，請先放下貨箱！");
        }
        boolean hasHarmful = sp.getActiveEffects().stream()
                .anyMatch(inst -> inst.getEffect().value().getCategory() == MobEffectCategory.HARMFUL);
        boolean needsHeal = sp.getHealth() < sp.getMaxHealth() - 0.1f
                || hasHarmful;
        if (!needsHeal) {
            return new CoreCampaignManager.ActionResult(true, "生命值與狀態皆已良好（花費 0 信用幣）。");
        }
        long cost = StarfallConfig.get().merchants().medbayHealCreditsCost();
        CompanionTacticsLogic.BillingResult billed = CompanionTacticsLogic.executeMerchantBilling(
                data.getLedger(), sp.getUUID(), false, cost, 0, 0, 0
        );
        if (!billed.ok()) {
            return new CoreCampaignManager.ActionResult(false, billed.reason());
        }
        sp.setHealth(sp.getMaxHealth());
        sp.getFoodData().setFoodLevel(20);
        sp.getFoodData().setSaturation(0.0f);
        // Remove ONLY harmful status effects (never strip buffs)
        for (MobEffectInstance inst : new java.util.ArrayList<>(sp.getActiveEffects())) {
            if (inst.getEffect().value().getCategory() == MobEffectCategory.HARMFUL) {
                sp.removeEffect(inst.getEffect());
            }
        }
        ClassLoadoutAndRefillService.tickActivePassives(sp);
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, "戰地醫官已完成治療並解除負面狀態（扣除個人信用幣 " + cost + "）。");
    }

    public static ItemStack buildOfferItemStack(Item item, MerchantConfig.OfferDef offer) {
        if (offer.vehicleEntityId() != null && !offer.vehicleEntityId().isBlank()) {
            ResourceLocation vRl = ResourceLocation.tryParse(offer.vehicleEntityId());
            if (vRl == null) return ItemStack.EMPTY;
            EntityType<?> et = BuiltInRegistries.ENTITY_TYPE.getOptional(vRl).orElse(null);
            if (et == null) return ItemStack.EMPTY;
            return ContainerBlockItem.createInstance(et);
        }
        if (offer.ammoId() != null && !offer.ammoId().isBlank()) {
            return ClassLoadoutAndRefillService.createTaczAmmoStack(offer.ammoId(), offer.count());
        }
        ItemStack st = new ItemStack(item, Math.max(1, offer.count()));
        if (offer.gunId() != null && !offer.gunId().isBlank()) {
            CompoundTag tag = new CompoundTag();
            tag.putString("GunId", offer.gunId());
            tag.putInt("GunCurrentAmmoCount", Math.max(0, offer.gunAmmo()));
            tag.putString("GunFireMode", offer.gunFireMode() == null || offer.gunFireMode().isBlank() ? "AUTO" : offer.gunFireMode().toUpperCase(Locale.ROOT));
            tag.putBoolean("HasBulletInBarrel", offer.gunAmmo() > 0);
            st.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        } else if (offer.attachmentId() != null && !offer.attachmentId().isBlank()) {
            CompoundTag tag = new CompoundTag();
            tag.putString("AttachmentId", offer.attachmentId());
            st.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        }
        return st;
    }

    public static int countRefinedAlloyIngots(ServerPlayer sp) {
        Item alloy = BuiltInRegistries.ITEM.get(ResourceLocation.parse("starfall_bastion:refined_alloy_ingot"));
        if (alloy == Items.AIR) return 0;
        int total = 0;
        Inventory inv = sp.getInventory();
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack st = inv.items.get(i);
            if (st.is(alloy)) total += st.getCount();
        }
        if (sp.getOffhandItem().is(alloy)) total += sp.getOffhandItem().getCount();
        return total;
    }

    public static boolean consumeRefinedAlloyIngots(ServerPlayer sp, int amount) {
        if (amount <= 0) return true;
        if (countRefinedAlloyIngots(sp) < amount) return false;
        Item alloy = BuiltInRegistries.ITEM.get(ResourceLocation.parse("starfall_bastion:refined_alloy_ingot"));
        int rem = amount;
        Inventory inv = sp.getInventory();
        for (int i = 0; i < inv.items.size() && rem > 0; i++) {
            ItemStack st = inv.items.get(i);
            if (st.is(alloy)) {
                int take = Math.min(rem, st.getCount());
                st.shrink(take);
                rem -= take;
            }
        }
        if (rem > 0 && sp.getOffhandItem().is(alloy)) {
            int take = Math.min(rem, sp.getOffhandItem().getCount());
            sp.getOffhandItem().shrink(take);
            rem -= take;
        }
        return rem == 0;
    }

    public static void refundRefinedAlloyIngots(ServerPlayer sp, int amount) {
        if (amount <= 0) return;
        Item alloy = BuiltInRegistries.ITEM.get(ResourceLocation.parse("starfall_bastion:refined_alloy_ingot"));
        if (alloy == Items.AIR) return;
        ItemStack st = new ItemStack(alloy, amount);
        if (!sp.getInventory().add(st)) {
            sp.drop(st, false);
        }
    }
}
