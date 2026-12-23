package com.starfall.bastion.companion;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.core.DownedLogic;
import com.starfall.bastion.defense.MffsAllyFilter;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.PhysicalCargoCarryService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.tacz.guns.api.event.common.EntityHurtByGunEvent;
import com.tacz.guns.api.event.common.EntityKillByGunEvent;
import com.tacz.guns.api.event.server.AmmoHitBlockEvent;
import com.tacz.guns.entity.EntityKineticBullet;
import com.tacz.guns.resource.pojo.data.gun.ExtraDamage;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.neoforged.neoforge.event.entity.ProjectileImpactEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import org.joml.Vector2d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Phase 5 Single-Soldier Tactical Companion AI Service:
 * - EasyNPC humanoid entities firing real TaCZ EntityKineticBullet projectiles
 * - 6 roles: rifleman / sapper / heavy / medic / marksman / at
 * - 6-state FSM: FOLLOW, HOLD, ENGAGE_COVER, RESCUE, YIELD_CONVOY, GATE_TRANSIT
 * - 100% zero friendly fire, zero companion loot drops, zero EasyNPC UI leakage
 * - Strict 20-TPS sliced execution & clean dawn rollback / cold-restart UUID rebinding
 */
public final class CompanionAiService {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallCompanion");
    public static final String TAG_COMPANION = "starfall_companion";
    public static final String TAG_SPAWNING = "starfall_companion_spawning";
    public static final String TAG_COMPANION_PREFIX = "starfall_companion_id_";
    public static final String TAG_OWNER_PREFIX = "starfall_companion_owner_";
    public static final String TAG_FRIENDLY = "starfall_friendly_defender";
    public static final String TAG_FRIENDLY_PROJ = "starfall_friendly_proj";
    public static final String TAG_AT_ROCKET = "starfall_friendly_at_rocket";
    public static final String TAG_AT_ROCKET_ENEMY = "starfall_at_rocket_enemy";
    public static final String TAG_AT_SPLASH_RADIUS = "starfall_at_r_";
    public static final String TAG_AT_SPLASH_DMG = "starfall_at_d_";

    private static final Map<String, BlockPos> CACHED_COVER_SPOT = new HashMap<>();
    private static final Map<String, Integer> CACHED_COVER_TICK = new HashMap<>();
    private static final Map<UUID, Long> LAST_COMPANION_INTERACT_TICK = new HashMap<>();
    private static final Map<String, Integer> LAST_DIRTY_SYNC_TICK = new HashMap<>();
    private static final Map<String, double[]> LAST_DIRTY_POS = new HashMap<>();
    private static List<CompanionTacticsLogic.MovingTruck> CACHED_CONVOY_TRUCKS = List.of();
    private static int LAST_TRUCK_CACHE_TICK = -999;
    private static volatile boolean bulletReflectInit = false;
    private static Field fAmmoId;
    private static Field fGunId;
    private static Field fLife;
    private static Field fSpeed;
    private static Field fGravity;
    private static Field fFriction;
    private static Field fPierce;
    private static Field fExplosion;
    private static Field fExplosionDestroy;
    private static Field fIsTracer;
    private static Field fStartPos;
    private static Field fDamageAmount;
    private static Field fDistanceAmount;
    private static Field fHeadShot;

    private CompanionAiService() {}

    public static void resetRuntime() {
        CACHED_COVER_SPOT.clear();
        CACHED_COVER_TICK.clear();
        LAST_COMPANION_INTERACT_TICK.clear();
        LAST_DIRTY_SYNC_TICK.clear();
        LAST_DIRTY_POS.clear();
        CACHED_CONVOY_TRUCKS = List.of();
        LAST_TRUCK_CACHE_TICK = -999;
    }

    private static synchronized void ensureBulletReflection() {
        if (bulletReflectInit) return;
        bulletReflectInit = true;
        try {
            Class<EntityKineticBullet> cls = EntityKineticBullet.class;
            fAmmoId = cls.getDeclaredField("ammoId"); fAmmoId.setAccessible(true);
            fGunId = cls.getDeclaredField("gunId"); fGunId.setAccessible(true);
            fLife = cls.getDeclaredField("life"); fLife.setAccessible(true);
            fSpeed = cls.getDeclaredField("speed"); fSpeed.setAccessible(true);
            fGravity = cls.getDeclaredField("gravity"); fGravity.setAccessible(true);
            fFriction = cls.getDeclaredField("friction"); fFriction.setAccessible(true);
            fPierce = cls.getDeclaredField("pierce"); fPierce.setAccessible(true);
            fExplosion = cls.getDeclaredField("explosion"); fExplosion.setAccessible(true);
            fExplosionDestroy = cls.getDeclaredField("explosionDestroyBlock"); fExplosionDestroy.setAccessible(true);
            fIsTracer = cls.getDeclaredField("isTracerAmmo"); fIsTracer.setAccessible(true);
            fStartPos = cls.getDeclaredField("startPos"); fStartPos.setAccessible(true);
            fDamageAmount = cls.getDeclaredField("damageAmount"); fDamageAmount.setAccessible(true);
            fDistanceAmount = cls.getDeclaredField("distanceAmount"); fDistanceAmount.setAccessible(true);
            fHeadShot = cls.getDeclaredField("headShot"); fHeadShot.setAccessible(true);
        } catch (Throwable t) {
            LOGGER.warn("[StarfallCompanion] EntityKineticBullet reflection unavailable: {}", t.toString());
        }
    }

    private static CoreCampaignManager.ActionResult checkPlayerActionGuard(ServerPlayer sp, CampaignSavedData data) {
        if (sp == null || sp.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可執行此操作。");
        }
        if (data.getPhase() == CampaignPhase.STAGING) {
            return new CoreCampaignManager.ActionResult(false, "開局定址階段無法執行此操作。");
        }
        if (data.getPendingDawnRestoreDay() > 0) {
            return new CoreCampaignManager.ActionResult(false, "黎明回溯進行中，請稍候完成後再試。");
        }
        if (DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "重傷倒地期間無法執行此操作。");
        }
        return null;
    }

    public static boolean isCompanionEntity(Entity e) {
        return e != null && e.getTags().contains(TAG_COMPANION);
    }

    public static boolean isFriendlyEntity(Entity e) {
        if (e == null) return false;
        if (MffsAllyFilter.isExplicitEnemy(e)) return false;
        if (e instanceof Player || e instanceof Villager) return true;
        if (e instanceof ConvoyVehicleAccess acc && acc.starfall$isConvoyControlled()) return true;
        Set<String> tags = e.getTags();
        if (tags != null && (tags.contains(TAG_FRIENDLY) || tags.contains(TAG_COMPANION)
                || tags.contains(BaseMerchantService.TAG_MERCHANT)
                || tags.contains("starfall_convoy_crew")
                || tags.contains("starfall_convoy_driver")
                || tags.contains("starfall_convoy_loader")
                || tags.contains("starfall_convoy_vehicle")
                || tags.contains("starfall_friendly_vehicle")
                || tags.contains("starfall_empl_entity"))) {
            return true;
        }
        if (e.getTeam() != null && ("starfall_allies".equals(e.getTeam().getName()) || "sb_allies".equals(e.getTeam().getName()))) {
            return true;
        }
        if (e instanceof VehicleEntity) return true;
        ResourceLocation k = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        if (k != null) {
            String ns = k.getNamespace();
            if ("easy_npc".equals(ns) || "tacz_turrets".equals(ns)) return true;
        }
        return false;
    }

    public static String extractCompanionId(Entity e) {
        if (e == null) return null;
        for (String t : e.getTags()) {
            if (t.startsWith(TAG_COMPANION_PREFIX)) {
                return t.substring(TAG_COMPANION_PREFIX.length());
            }
        }
        return null;
    }

    public static void assignAllyTeam(ServerLevel ow, Entity ent) {
        Scoreboard sb = ow.getScoreboard();
        PlayerTeam team = sb.getPlayerTeam("starfall_allies");
        if (team == null) {
            team = sb.addPlayerTeam("starfall_allies");
            team.setAllowFriendlyFire(false);
        } else {
            team.setAllowFriendlyFire(false);
        }
        String name = ent.getScoreboardName();
        if (sb.getPlayersTeam(name) != team) {
            sb.addPlayerToTeam(name, team);
        }
    }

    // --- Hiring / Dismiss / Order / Recall / Transfer ---

    public static CoreCampaignManager.ActionResult hireCompanion(ServerPlayer owner, String roleId) {
        if (owner == null || owner.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可招募隨從。");
        }
        ServerLevel ow = owner.getServer().overworld();
        if (owner.level() != ow) {
            return new CoreCampaignManager.ActionResult(false, "請返回主世界後再招募隨從。");
        }
        CampaignSavedData data = CampaignSavedData.get(ow);
        CoreCampaignManager.ActionResult guard = checkPlayerActionGuard(owner, data);
        if (guard != null) return guard;
        if (PhysicalCargoCarryService.isCarryingCrate(data, owner.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法招募隨從，請先放下貨箱！");
        }
        CompanionConfig cfg = StarfallConfig.get().companions();
        CompanionAndMerchantStore store = data.getCompanionStore();
        StructureRegistry.StructureEntry barracks = data.getStructureRegistry().findBySlot("barracks_quarters");
        int barracksTier = barracks != null ? barracks.tier() : 0;

        String normRole = roleId == null ? "" : roleId.trim().toLowerCase(Locale.ROOT);
        long personalBal = data.getLedger().getCredits(owner.getUUID());
        int alloyAvail = BaseMerchantService.countRefinedAlloyIngots(owner);

        CompanionTacticsLogic.HireValidationResult v = CompanionTacticsLogic.validateHire(
                cfg, store, owner.getUUID(), normRole, barracksTier, personalBal, alloyAvail
        );
        if (!v.ok()) {
            return new CoreCampaignManager.ActionResult(false, v.reason());
        }
        CompanionConfig.RoleDef role = cfg.role(normRole);

        // Atomic personal-credits + physical-alloy deduction
        CompanionTacticsLogic.BillingResult billed = CompanionTacticsLogic.executeMerchantBilling(
                data.getLedger(), owner.getUUID(), false, role.creditsCost(), role.alloyCost(), alloyAvail, 0L
        );
        if (!billed.ok()) {
            return new CoreCampaignManager.ActionResult(false, billed.reason());
        }
        if (role.alloyCost() > 0 && !BaseMerchantService.consumeRefinedAlloyIngots(owner, role.alloyCost())) {
            CompanionTacticsLogic.rollbackMerchantBilling(data.getLedger(), owner.getUUID(), billed);
            return new CoreCampaignManager.ActionResult(false, "扣除背包精煉合金錠失敗，已全額退回信用幣。");
        }

        Vec3 safeSpawn = findSafeTeleportPos(ow, owner.getX(), owner.getY(), owner.getZ(), 1.5, 1.5);
        double sx = safeSpawn.x;
        double sy = safeSpawn.y;
        double sz = safeSpawn.z;

        CompanionAndMerchantStore.CompanionRecord rec = new CompanionAndMerchantStore.CompanionRecord(store.allocateCompanionId());
        rec.ownerUuid = owner.getUUID().toString();
        rec.ownerName = owner.getScoreboardName();
        rec.roleId = role.roleId();
        rec.order = CompanionAndMerchantStore.CompanionOrder.FOLLOW;
        rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
        rec.x = sx;
        rec.y = sy;
        rec.z = sz;
        rec.holdX = sx;
        rec.holdY = sy;
        rec.holdZ = sz;
        rec.maxHp = (float) role.maxHp();
        rec.hp = rec.maxHp;
        rec.ammoInMag = role.magSize();
        rec.reloadTicksRemaining = 0;
        rec.alive = true;
        rec.createdDay = Math.max(1, data.getDayNumber());
        rec.needsRespawn = false;

        Entity npc = spawnCompanionEntity(ow, rec, role);
        if (npc == null) {
            if (role.alloyCost() > 0) BaseMerchantService.refundRefinedAlloyIngots(owner, role.alloyCost());
            CompanionTacticsLogic.rollbackMerchantBilling(data.getLedger(), owner.getUUID(), billed);
            return new CoreCampaignManager.ActionResult(false, "實體生成失敗，已全額退回招募費用。");
        }
        rec.entityUuid = npc.getUUID().toString();
        store.putCompanion(rec);
        data.setDirty();
        int newCount = store.countAliveByOwner(owner.getUUID());
        return new CoreCampaignManager.ActionResult(true,
                String.format("已招募 %s [%s]（個人編制 %d/%d，扣個人幣 %d%s）",
                        role.label(), rec.id, newCount, v.ownerCap(),
                        role.creditsCost(), role.alloyCost() > 0 ? " + 合金 " + role.alloyCost() : ""));
    }

    public static CoreCampaignManager.ActionResult dismissCompanion(ServerPlayer owner, String targetId) {
        if (owner == null || owner.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可遣散隨從。");
        }
        ServerLevel ow = owner.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        CoreCampaignManager.ActionResult guard = checkPlayerActionGuard(owner, data);
        if (guard != null) return guard;
        if (PhysicalCargoCarryService.isCarryingCrate(data, owner.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法遣散隨從，請先放下貨箱！");
        }
        CompanionAndMerchantStore store = data.getCompanionStore();
        if ("all".equalsIgnoreCase(targetId)) {
            List<CompanionAndMerchantStore.CompanionRecord> owned = store.listCompanionsByOwner(owner.getUUID());
            if (owned.isEmpty()) return new CoreCampaignManager.ActionResult(false, "你目前沒有存活的隨從。");
            for (CompanionAndMerchantStore.CompanionRecord r : owned) {
                discardCompanionEntity(ow, store, r);
                evictCompanionCaches(r.id);
                store.removeCompanion(r.id);
            }
            data.setDirty();
            return new CoreCampaignManager.ActionResult(true, "已遣散全部個人隨從（共 " + owned.size() + " 名）。");
        }
        CompanionAndMerchantStore.CompanionRecord rec = store.getCompanion(targetId);
        if (rec == null || !owner.getUUID().toString().equalsIgnoreCase(rec.ownerUuid)) {
            return new CoreCampaignManager.ActionResult(false, "找不到屬於你的隨從 ID：" + targetId);
        }
        discardCompanionEntity(ow, store, rec);
        evictCompanionCaches(rec.id);
        store.removeCompanion(rec.id);
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, "已遣散隨從 " + rec.id + " (" + rec.roleId + ")。");
    }

    public static CoreCampaignManager.ActionResult setOwnerOrder(ServerPlayer owner, CompanionAndMerchantStore.CompanionOrder order) {
        if (owner == null || owner.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可發令。");
        }
        ServerLevel ow = owner.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        CoreCampaignManager.ActionResult guard = checkPlayerActionGuard(owner, data);
        if (guard != null) return guard;
        List<CompanionAndMerchantStore.CompanionRecord> owned = data.getCompanionStore().listCompanionsByOwner(owner.getUUID());
        if (owned.isEmpty()) return new CoreCampaignManager.ActionResult(false, "你目前沒有存活的隨從。");
        for (CompanionAndMerchantStore.CompanionRecord r : owned) {
            r.order = order;
            if (order == CompanionAndMerchantStore.CompanionOrder.HOLD) {
                Entity e = findEntity(ow, r);
                r.holdX = e != null ? e.getX() : r.x;
                r.holdY = e != null ? e.getY() : r.y;
                r.holdZ = e != null ? e.getZ() : r.z;
                r.fsmState = CompanionAndMerchantStore.CompanionFsmState.HOLD;
            } else {
                r.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
            }
        }
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true,
                "已令 " + owned.size() + " 名隨從切換為：" + (order == CompanionAndMerchantStore.CompanionOrder.HOLD ? "定點駐守 (HOLD)" : "跟隨護衛 (FOLLOW)"));
    }

    public static CoreCampaignManager.ActionResult recallOwnerSquad(ServerPlayer owner, boolean bypassCooldown) {
        if (owner == null || owner.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "僅玩家可召回隨從。");
        }
        ServerLevel ow = owner.getServer().overworld();
        if (owner.level() != ow) {
            return new CoreCampaignManager.ActionResult(false, "請返回主世界後再緊急召回隨從。");
        }
        CampaignSavedData data = CampaignSavedData.get(ow);
        CoreCampaignManager.ActionResult guard = checkPlayerActionGuard(owner, data);
        if (guard != null) return guard;
        if (PhysicalCargoCarryService.isCarryingCrate(data, owner.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法召回隨從，請先放下貨箱！");
        }
        CompanionConfig cfg = StarfallConfig.get().companions();
        CompanionAndMerchantStore store = data.getCompanionStore();
        List<CompanionAndMerchantStore.CompanionRecord> owned = store.listCompanionsByOwner(owner.getUUID());
        if (owned.isEmpty()) return new CoreCampaignManager.ActionResult(false, "你目前沒有存活的隨從。");

        CompanionAndMerchantStore.PlayerClassRecord pRec = store.getOrCreatePlayerClass(owner.getUUID());
        long now = ow.getGameTime();
        long cdTicks = cfg.recallCooldownSeconds() * 20L;
        if (!bypassCooldown && (now - pRec.lastRecallGameTime) < cdTicks) {
            long rem = Math.max(1L, (cdTicks - (now - pRec.lastRecallGameTime) + 19L) / 20L);
            return new CoreCampaignManager.ActionResult(false, "緊急召回冷卻中（剩餘 " + rem + " 秒）。");
        }

        int i = 0;
        for (CompanionAndMerchantStore.CompanionRecord r : owned) {
            double ang = (Math.PI * 2.0 * i) / Math.max(1, owned.size());
            Vec3 safePos = findSafeTeleportPos(ow, owner.getX(), owner.getY(), owner.getZ(), Math.cos(ang) * 2.5, Math.sin(ang) * 2.5);
            double tx = safePos.x;
            double ty = safePos.y;
            double tz = safePos.z;
            evictCompanionCaches(r.id);
            r.order = CompanionAndMerchantStore.CompanionOrder.FOLLOW;
            r.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
            r.x = tx;
            r.y = ty;
            r.z = tz;
            Entity ent = findEntity(ow, r);
            if (ent != null) {
                ent.teleportTo(ow, tx, ty, tz, Set.of(), ent.getYRot(), ent.getXRot());
                ent.setDeltaMovement(Vec3.ZERO);
                ent.fallDistance = 0.0f;
                r.needsRespawn = false;
            } else {
                // Discard old unloaded entity cleanly and respawn immediately at owner's loaded chunk
                if (r.entityUuid != null && !r.entityUuid.isBlank()) {
                    store.addPendingDiscardUuid(r.entityUuid);
                    r.entityUuid = "";
                }
                CompanionConfig.RoleDef role = cfg.role(r.roleId);
                Entity respawned = role != null ? spawnCompanionEntity(ow, r, role) : null;
                if (respawned != null) {
                    r.entityUuid = respawned.getUUID().toString();
                    r.needsRespawn = false;
                } else {
                    r.needsRespawn = true;
                }
            }
            i++;
        }
        pRec.lastRecallGameTime = now;
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, "已緊急召回 " + owned.size() + " 名隨從至身邊（冷卻 " + cfg.recallCooldownSeconds() + "s）。");
    }

    public static CoreCampaignManager.ActionResult transferCompanion(ServerPlayer owner, String companionId, ServerPlayer target) {
        if (owner == null || target == null || owner.getServer() == null) {
            return new CoreCampaignManager.ActionResult(false, "無效的移交參數。");
        }
        if (owner.getUUID().equals(target.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "不能移交給自己。");
        }
        ServerLevel ow = owner.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        CoreCampaignManager.ActionResult guard = checkPlayerActionGuard(owner, data);
        if (guard != null) return guard;
        if (PhysicalCargoCarryService.isCarryingCrate(data, owner.getUUID())) {
            return new CoreCampaignManager.ActionResult(false, "雙手搬運重箱期間無法移交隨從，請先放下貨箱！");
        }
        CompanionConfig cfg = StarfallConfig.get().companions();
        CompanionAndMerchantStore store = data.getCompanionStore();
        CompanionAndMerchantStore.CompanionRecord rec = store.getCompanion(companionId);
        if (rec == null || !rec.alive || !owner.getUUID().toString().equalsIgnoreCase(rec.ownerUuid)) {
            return new CoreCampaignManager.ActionResult(false, "找不到屬於你的隨從 ID：" + companionId);
        }
        StructureRegistry.StructureEntry barracks = data.getStructureRegistry().findBySlot("barracks_quarters");
        int cap = cfg.perPlayerCap(barracks != null ? barracks.tier() : 0);
        int targetCount = store.countAliveByOwner(target.getUUID());
        if (targetCount >= cap) {
            return new CoreCampaignManager.ActionResult(false, "隊友 " + target.getScoreboardName() + " 的個人小隊已達上限 (" + targetCount + "/" + cap + ")。");
        }

        Entity ent = findEntity(ow, rec);
        if (ent != null) {
            ent.removeTag(TAG_OWNER_PREFIX + rec.ownerUuid);
            ent.addTag(TAG_OWNER_PREFIX + target.getUUID());
        }
        rec.ownerUuid = target.getUUID().toString();
        rec.ownerName = target.getScoreboardName();
        rec.order = CompanionAndMerchantStore.CompanionOrder.FOLLOW;
        rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, "已將隨從 " + rec.id + " (" + rec.roleId + ") 移交給 " + target.getScoreboardName() + "。");
    }

    // --- Entity Lifecycle & Rebinding ---

    public static Entity spawnCompanionEntity(ServerLevel ow, CompanionAndMerchantStore.CompanionRecord rec, CompanionConfig.RoleDef role) {
        EntityType<?> npcType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("easy_npc:humanoid"));
        if (npcType == EntityType.PIG) {
            npcType = EntityType.VILLAGER;
        }
        Entity npc = npcType.create(ow, null, BlockPos.containing(rec.x, rec.y, rec.z), MobSpawnType.EVENT, true, false);
        if (npc == null) return null;
        npc.moveTo(rec.x, rec.y, rec.z, 0.0f, 0.0f);
        npc.addTag(TAG_COMPANION);
        npc.addTag(TAG_SPAWNING);
        npc.addTag(TAG_COMPANION_PREFIX + rec.id);
        npc.addTag(TAG_OWNER_PREFIX + rec.ownerUuid);
        npc.addTag(TAG_FRIENDLY);
        npc.setCustomName(Component.literal("§b[" + shortRoleZh(role.roleId()) + "] §f" + rec.id));
        npc.setCustomNameVisible(true);

        if (npc instanceof Mob mob) {
            mob.setPersistenceRequired();
            mob.setCanPickUpLoot(false);
            NpcCombatNormalizer.applyCombatSoldier(mob);
            setBaseAttr(mob.getAttribute(Attributes.MAX_HEALTH), role.maxHp());
            setBaseAttr(mob.getAttribute(Attributes.ARMOR), role.armor());
            setBaseAttr(mob.getAttribute(Attributes.MOVEMENT_SPEED), role.moveSpeed());
            setBaseAttr(mob.getAttribute(Attributes.FOLLOW_RANGE), Math.max(48.0, role.engageRange() + 8.0));
            mob.setHealth(Math.max(1.0f, Math.min((float) role.maxHp(), rec.hp > 0 ? rec.hp : (float) role.maxHp())));
            equipVisualLoadout(mob, role);
        }
        assignAllyTeam(ow, npc);
        try {
            if (!ow.addFreshEntity(npc)) return null;
        } finally {
            npc.removeTag(TAG_SPAWNING);
        }
        return npc;
    }

    private static void equipVisualLoadout(Mob mob, CompanionConfig.RoleDef role) {
        Item gunItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("tacz:modern_kinetic_gun"));
        if (gunItem != Items.AIR) {
            ItemStack gun = new ItemStack(gunItem, 1);
            CompoundTag tag = new CompoundTag();
            tag.putString("GunId", role.gunId());
            tag.putInt("GunCurrentAmmoCount", role.magSize());
            tag.putString("GunFireMode", role.isMarksman() || role.isAntiTank() ? "SEMI" : "AUTO");
            tag.putBoolean("HasBulletInBarrel", true);
            gun.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
            mob.setItemSlot(EquipmentSlot.MAINHAND, gun);
        }
        Item chest = role.isAntiTank() || "heavy".equals(role.roleId()) ? Items.IRON_CHESTPLATE : Items.CHAINMAIL_CHESTPLATE;
        mob.setItemSlot(EquipmentSlot.CHEST, new ItemStack(chest));
        mob.setDropChance(EquipmentSlot.MAINHAND, 0.0f);
        mob.setDropChance(EquipmentSlot.CHEST, 0.0f);
        mob.setDropChance(EquipmentSlot.HEAD, 0.0f);
        mob.setDropChance(EquipmentSlot.LEGS, 0.0f);
        mob.setDropChance(EquipmentSlot.FEET, 0.0f);
    }

    public static void evictCompanionCaches(String id) {
        if (id != null) {
            CACHED_COVER_SPOT.remove(id);
            CACHED_COVER_TICK.remove(id);
            LAST_DIRTY_SYNC_TICK.remove(id);
            LAST_DIRTY_POS.remove(id);
        }
    }

    public static void applyRoleAttributesToLiveMob(Mob mob, CompanionConfig.RoleDef role) {
        if (mob == null || role == null) return;
        setBaseAttr(mob.getAttribute(Attributes.MAX_HEALTH), role.maxHp());
        setBaseAttr(mob.getAttribute(Attributes.ARMOR), role.armor());
        setBaseAttr(mob.getAttribute(Attributes.MOVEMENT_SPEED), role.moveSpeed());
        setBaseAttr(mob.getAttribute(Attributes.FOLLOW_RANGE), Math.max(48.0, role.engageRange() + 8.0));
        if (mob.getHealth() > mob.getMaxHealth()) {
            mob.setHealth(mob.getMaxHealth());
        }
    }

    public static void refreshAllLiveAttributes(ServerLevel ow, CampaignSavedData data) {
        if (ow == null || data == null) return;
        CompanionConfig cfg = StarfallConfig.get().companions();
        boolean dirty = false;
        for (CompanionAndMerchantStore.CompanionRecord rec : data.getCompanionStore().allCompanions()) {
            if (!rec.alive) continue;
            CompanionConfig.RoleDef role = cfg.role(rec.roleId);
            if (role == null) {
                rec.roleId = cfg.roles().keySet().stream().findFirst().orElse("rifleman");
                role = cfg.role(rec.roleId);
                dirty = true;
            }
            Entity e = findEntity(ow, rec);
            if (e instanceof Mob mob && role != null) {
                applyRoleAttributesToLiveMob(mob, role);
            }
        }
        if (dirty) data.setDirty();
    }

    public static void discardCompanionEntity(ServerLevel ow, CompanionAndMerchantStore store, CompanionAndMerchantStore.CompanionRecord rec) {
        Entity e = findEntity(ow, rec);
        if (e != null) {
            e.discard();
        } else if (rec.entityUuid != null && !rec.entityUuid.isBlank()) {
            store.addPendingDiscardUuid(rec.entityUuid);
        }
    }

    /** Fast periodic check: skips full ow.getAllEntities() scan when every loaded companion is bound and live. */
    public static void rebindOrRespawnLoadedFast(ServerLevel ow, CampaignSavedData data) {
        CompanionAndMerchantStore store = data.getCompanionStore();
        boolean needsFull = false;
        for (CompanionAndMerchantStore.CompanionRecord rec : store.allCompanions()) {
            if (!rec.alive) continue;
            if (!rec.needsRespawn && findEntity(ow, rec) != null) continue;
            long ck = ChunkPos.asLong(BlockPos.containing(rec.x, rec.y, rec.z));
            if (rec.entityUuid == null || rec.entityUuid.isBlank() || ow.areEntitiesLoaded(ck)) {
                needsFull = true;
                break;
            }
        }
        if (needsFull) {
            rebindOrRespawnLoaded(ow, data);
        }
    }

    public static void rebindOrRespawnLoaded(ServerLevel ow, CampaignSavedData data) {
        CompanionConfig cfg = StarfallConfig.get().companions();
        CompanionAndMerchantStore store = data.getCompanionStore();
        boolean dirty = false;
        // Clean orphaned duplicate companion entities first
        for (Entity e : ow.getAllEntities()) {
            if (!isCompanionEntity(e)) continue;
            if (store.consumePendingDiscardUuid(e.getUUID().toString())) {
                e.discard();
                dirty = true;
                continue;
            }
            String cid = extractCompanionId(e);
            CompanionAndMerchantStore.CompanionRecord rec = cid != null ? store.getCompanion(cid) : null;
            if (rec == null || !rec.alive) {
                e.discard();
                continue;
            }
            if (!rec.entityUuid.isBlank() && !rec.entityUuid.equalsIgnoreCase(e.getUUID().toString())) {
                e.discard();
                continue;
            }
            rec.entityUuid = e.getUUID().toString();
            syncCompanionOwnerAndDawnState(ow, e, rec, true);
            if (rec.needsRespawn) {
                rec.needsRespawn = false;
                dirty = true;
            }
            assignAllyTeam(ow, e);
            if (e instanceof Mob mob) {
                mob.goalSelector.removeAllGoals(g -> true);
                mob.targetSelector.removeAllGoals(g -> true);
            }
        }
        // Respawn any record explicitly marked needsRespawn whose chunk is loaded
        for (CompanionAndMerchantStore.CompanionRecord rec : store.allCompanions()) {
            if (!rec.alive || !rec.needsRespawn) continue;
            Entity already = findEntity(ow, rec);
            if (already != null) {
                syncCompanionOwnerAndDawnState(ow, already, rec, true);
                rec.needsRespawn = false;
                dirty = true;
                continue;
            }
            long ck = ChunkPos.asLong(BlockPos.containing(rec.x, rec.y, rec.z));
            if (!ow.areEntitiesLoaded(ck)) continue;
            CompanionConfig.RoleDef role = cfg.role(rec.roleId);
            if (role == null) continue;
            Entity spawned = spawnCompanionEntity(ow, rec, role);
            if (spawned != null) {
                rec.entityUuid = spawned.getUUID().toString();
                rec.needsRespawn = false;
                dirty = true;
            }
        }
        if (dirty) data.setDirty();
    }

    public static void syncCompanionOwnerAndDawnState(ServerLevel ow, Entity e, CompanionAndMerchantStore.CompanionRecord rec, boolean allowTeleport) {
        if (e == null || rec == null) return;
        if (rec.ownerUuid != null && !rec.ownerUuid.isBlank()) {
            for (String t : new ArrayList<>(e.getTags())) {
                if (t.startsWith(TAG_OWNER_PREFIX)) {
                    e.removeTag(t);
                }
            }
            e.addTag(TAG_OWNER_PREFIX + rec.ownerUuid);
        }
        if (rec.needsRespawn) {
            if (allowTeleport) {
                e.teleportTo(ow, rec.x, rec.y, rec.z, Set.of(), e.getYRot(), e.getXRot());
                e.fallDistance = 0.0f;
            }
            if (e instanceof LivingEntity le) {
                le.setHealth(Math.max(1.0f, Math.min(le.getMaxHealth(), rec.hp)));
            }
        }
    }

    public static Entity findEntity(ServerLevel ow, CompanionAndMerchantStore.CompanionRecord rec) {
        if (rec == null || rec.entityUuid == null || rec.entityUuid.isBlank()) return null;
        try {
            Entity e = ow.getEntity(UUID.fromString(rec.entityUuid));
            if (e != null && e.isAlive()) return e;
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    // --- Main Sliced Tactical AI Tick (< 3ms/tick budget) ---

    public static void tickCompanions(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int tickCounter, boolean paused) {
        CompanionConfig cfg = StarfallConfig.get().companions();
        CompanionAndMerchantStore store = data.getCompanionStore();
        List<CompanionAndMerchantStore.CompanionRecord> all = new ArrayList<>();
        for (CompanionAndMerchantStore.CompanionRecord r : store.allCompanions()) {
            if (r.alive) all.add(r);
        }
        if (all.isEmpty()) return;

        // Cache active moving convoy trucks every 5 ticks (avoids 20x/s full entity scan)
        if (tickCounter - LAST_TRUCK_CACHE_TICK >= 5 || tickCounter < LAST_TRUCK_CACHE_TICK) {
            CACHED_CONVOY_TRUCKS = collectMovingConvoyTrucks(ow, data);
            LAST_TRUCK_CACHE_TICK = tickCounter;
        }
        List<CompanionTacticsLogic.MovingTruck> trucks = CACHED_CONVOY_TRUCKS;

        // Compute rescue assignments ONLY when there are downed players in Overworld
        List<CompanionTacticsLogic.DownedPlayerInfo> downedList = new ArrayList<>();
        if (!paused) {
            for (DownedLogic.DownedRecord dr : data.getDownedLogic().listDowned()) {
                ServerPlayer sp = srv.getPlayerList().getPlayer(dr.playerUuid);
                if (sp != null && sp.isAlive() && sp.level() == ow) {
                    downedList.add(new CompanionTacticsLogic.DownedPlayerInfo(sp.getUUID(), sp.getX(), sp.getY(), sp.getZ()));
                }
            }
        }
        Map<String, CompanionTacticsLogic.RescueAssignment> rescues = Map.of();
        if (!paused && !downedList.isEmpty()) {
            List<CompanionTacticsLogic.CompanionRescuerInfo> rescuerInfos = new ArrayList<>(all.size());
            for (CompanionAndMerchantStore.CompanionRecord r : all) {
                CompanionConfig.RoleDef role = cfg.role(r.roleId);
                if (role == null) continue;
                Entity ent = findEntity(ow, r);
                if (ent == null) continue;
                rescuerInfos.add(new CompanionTacticsLogic.CompanionRescuerInfo(
                        r.id, parseUuid(r.ownerUuid), role.isMedic(), ent.getX(), ent.getY(), ent.getZ()
                ));
            }
            rescues = CompanionTacticsLogic.assignRescuers(downedList, rescuerInfos, cfg);
        }

        boolean anyDirty = false;
        int stride = Math.max(1, cfg.aiTickSliceStride());
        for (int idx = 0; idx < all.size(); idx++) {
            CompanionAndMerchantStore.CompanionRecord rec = all.get(idx);
            if (rec.fireCooldownTicks > 0) rec.fireCooldownTicks--;
            if (rec.auxCooldownTicks > 0) rec.auxCooldownTicks--;
            if (rec.reloadTicksRemaining > 0) {
                rec.reloadTicksRemaining--;
                if (rec.reloadTicksRemaining == 0) {
                    CompanionConfig.RoleDef r = cfg.role(rec.roleId);
                    rec.ammoInMag = r != null ? r.magSize() : 30;
                    anyDirty = true;
                }
            }
            if ((idx % stride) != (tickCounter % stride)) continue;

            Entity rawEnt = findEntity(ow, rec);
            if (!(rawEnt instanceof Mob mob)) {
                // Rely on CompanionAndMerchantManager 100-tick periodic sweep (avoid per-tick getAllEntities storm)
                continue;
            }
            CompanionConfig.RoleDef role = cfg.role(rec.roleId);
            if (role == null) continue;

            // Do NOT overwrite dawn rollback coordinates/HP while needsRespawn is still pending!
            if (rec.needsRespawn) {
                syncCompanionOwnerAndDawnState(ow, mob, rec, true);
                rec.needsRespawn = false;
                anyDirty = true;
            }
            // Sync position & HP snapshot and mark CampaignSavedData dirty on meaningful change / periodic drift
            float prevHp = rec.hp;
            double[] lastDirtyPos = LAST_DIRTY_POS.get(rec.id);
            if (lastDirtyPos == null) {
                lastDirtyPos = new double[]{rec.x, rec.y, rec.z};
                LAST_DIRTY_POS.put(rec.id, lastDirtyPos);
            }
            rec.x = mob.getX();
            rec.y = mob.getY();
            rec.z = mob.getZ();
            rec.hp = mob.getHealth();
            rec.maxHp = mob.getMaxHealth();
            if (mob.isInWall()) {
                double safeY = com.starfall.bastion.building.ChunkSectionBatchWriter.findSafeLiftY(ow, mob, Mth.floor(mob.getY()) + 1);
                if (safeY > mob.getY() + 0.05) {
                    mob.teleportTo(mob.getX(), safeY, mob.getZ());
                    mob.setDeltaMovement(Vec3.ZERO);
                    mob.fallDistance = 0.0f;
                    rec.y = safeY;
                    anyDirty = true;
                }
            }
            int lastDirty = LAST_DIRTY_SYNC_TICK.getOrDefault(rec.id, -999);
            if (Math.abs(rec.hp - prevHp) > 0.5f) {
                anyDirty = true;
                LAST_DIRTY_SYNC_TICK.put(rec.id, tickCounter);
                LAST_DIRTY_POS.put(rec.id, new double[]{rec.x, rec.y, rec.z});
            } else if ((tickCounter - lastDirty) >= 100 || tickCounter < lastDirty) {
                double dx = rec.x - lastDirtyPos[0];
                double dy = rec.y - lastDirtyPos[1];
                double dz = rec.z - lastDirtyPos[2];
                if (dx * dx + dy * dy + dz * dz > 1.0) {
                    anyDirty = true;
                    LAST_DIRTY_SYNC_TICK.put(rec.id, tickCounter);
                    LAST_DIRTY_POS.put(rec.id, new double[]{rec.x, rec.y, rec.z});
                }
            }

            ServerPlayer owner = resolveOwner(srv, rec.ownerUuid);
            if (owner != null && owner.level() != ow) owner = null;

            // Priority 1: YIELD_CONVOY (always dodge MOVING same-deck supply trucks!)
            CompanionTacticsLogic.YieldDecision yield = CompanionTacticsLogic.evaluateConvoyYield(
                    mob.getX(), mob.getY(), mob.getZ(), trucks,
                    cfg.convoyYieldForwardMeters(), cfg.convoyYieldLateralMeters(), cfg.convoyYieldProximityMeters()
            );
            if (yield.shouldYield()) {
                rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.YIELD_CONVOY;
                moveMobToward(mob, yield.targetX(), mob.getY(), yield.targetZ(), role.moveSpeed() * 1.15);
                continue;
            }

            if (paused) {
                // During daytime non-combat pause still keep follow/gate transit active without firing
                if (rec.order == CompanionAndMerchantStore.CompanionOrder.FOLLOW && owner != null) {
                    stepFollowOrGateTransit(ow, data, mob, rec, owner, cfg, role);
                } else {
                    rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.HOLD;
                }
                continue;
            }

            // Priority 2: RESCUE exact assigned downed player (Medic 5s priority, non-medic 10s fallback)
            CompanionTacticsLogic.RescueAssignment rescue = rescues.get(rec.id);
            if (rescue != null && rescue.downedPlayerUuid() != null) {
                ServerPlayer downedTarget = srv.getPlayerList().getPlayer(rescue.downedPlayerUuid());
                if (downedTarget != null && downedTarget.isAlive() && downedTarget.level() == ow) {
                    rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.RESCUE;
                    double dSq = mob.distanceToSqr(downedTarget);
                    if (dSq > 9.0) {
                        stepMoveWithGate(ow, data, mob, downedTarget.getX(), downedTarget.getY(), downedTarget.getZ(), role.moveSpeed() * 1.25);
                    } else {
                        mob.getNavigation().stop();
                        mob.getLookControl().setLookAt(downedTarget);
                        float step = (stride / 20.0f) / Math.max(1.0f, rescue.reviveSeconds());
                        float targetHp = rescue.isMedic()
                                ? Math.max(6.0f, downedTarget.getMaxHealth() * rescue.healTargetRatio())
                                : rescue.nonMedicHealHp();
                        boolean done = DownedAndRelicManager.aiMedicReviveStep(downedTarget, step, targetHp);
                        ow.sendParticles(ParticleTypes.HEART, downedTarget.getX(), downedTarget.getY() + 0.6, downedTarget.getZ(), 1, 0.2, 0.2, 0.2, 0.01);
                        if (done) {
                            downedTarget.sendSystemMessage(Component.literal("§a[隨從救援] §f" + role.label() + " [" + rec.id + "] 已將你拉起！"));
                        }
                    }
                    continue;
                }
            }

            // Priority 2b: FOLLOW >48m catch-up teleport BEFORE combat engagement (unless rescuing or owner airborne in aircraft)
            if (rec.order == CompanionAndMerchantStore.CompanionOrder.FOLLOW && owner != null
                    && !(owner.isPassenger() && com.starfall.bastion.logistics.VehicleHooks.isAircraft(owner.getVehicle()))
                    && mob.distanceToSqr(owner) > cfg.followTeleportDistance() * cfg.followTeleportDistance()) {
                if (stepFollowOrGateTransit(ow, data, mob, rec, owner, cfg, role)) {
                    anyDirty = true;
                }
                continue;
            }

            // Priority 3: ENGAGE_COVER (real TaCZ ballistics + reload + cover seeking)
            CompanionTacticsLogic.TargetCandidate target = scanBestHostile(ow, mob, role);
            if (target != null) {
                rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.ENGAGE_COVER;
                Entity targetEnt = findHostileEntityById(ow, mob, role.engageRange(), target.id());
                double dist = Math.hypot(target.x() - mob.getX(), target.z() - mob.getZ());
                if (targetEnt != null) {
                    mob.getLookControl().setLookAt(targetEnt, 30.0f, 30.0f);
                }
                if (dist < role.minPreferredRange() && (role.isMarksman() || role.isAntiTank())) {
                    // Maintain safe standoff distance
                    double dx = mob.getX() - target.x();
                    double dz = mob.getZ() - target.z();
                    double l = Math.max(0.1, Math.hypot(dx, dz));
                    moveMobToward(mob, mob.getX() + (dx / l) * 6.0, mob.getY(), mob.getZ() + (dz / l) * 6.0, role.moveSpeed() * 1.1);
                } else {
                    BlockPos cover = CACHED_COVER_SPOT.get(rec.id);
                    int lastCovTick = CACHED_COVER_TICK.getOrDefault(rec.id, -999);
                    if (cover == null || (tickCounter - lastCovTick) >= 12) {
                        cover = findHalfCoverSpot(ow, mob, target.x(), target.z(), cfg.coverSearchRadius(), role);
                        if (cover != null) CACHED_COVER_SPOT.put(rec.id, cover);
                        else CACHED_COVER_SPOT.remove(rec.id);
                        CACHED_COVER_TICK.put(rec.id, tickCounter);
                    }
                    if (cover != null && mob.distanceToSqr(cover.getX() + 0.5, cover.getY(), cover.getZ() + 0.5) > 2.25) {
                        moveMobToward(mob, cover.getX() + 0.5, cover.getY(), cover.getZ() + 0.5, role.moveSpeed());
                    } else if (rec.order == CompanionAndMerchantStore.CompanionOrder.HOLD) {
                        mob.getNavigation().stop();
                    }
                }
                if (rec.reloadTicksRemaining <= 0 && rec.fireCooldownTicks <= 0 && targetEnt != null) {
                    if (rec.ammoInMag <= 0) {
                        rec.reloadTicksRemaining = role.reloadTicks();
                    } else {
                        if (fireTaCZBullet(ow, mob, targetEnt, role)) {
                            rec.ammoInMag--;
                            rec.fireCooldownTicks = role.fireIntervalTicks();
                            anyDirty = true;
                            if (rec.ammoInMag <= 0) {
                                rec.reloadTicksRemaining = role.reloadTicks();
                            }
                        } else {
                            rec.fireCooldownTicks = Math.max(5, role.fireIntervalTicks());
                        }
                    }
                }
                continue;
            }

            // Priority 4: Out-of-combat utility (Medic ally heal / Sapper vehicle & turret repair)
            if (rec.auxCooldownTicks <= 0) {
                if (role.isMedic()) {
                    if (tryMedicIdleHeal(ow, mob, cfg)) {
                        rec.auxCooldownTicks = cfg.medicAuraHealIntervalTicks();
                    }
                } else if (role.canAutoRepair()) {
                    if (trySapperAutoRepair(ow, mob, cfg)) {
                        rec.auxCooldownTicks = cfg.sapperRepairIntervalTicks();
                    }
                }
            }

            // Priority 5: FOLLOW (with gate transit & >48m teleport) or HOLD return
            if (rec.order == CompanionAndMerchantStore.CompanionOrder.FOLLOW && owner != null) {
                stepFollowOrGateTransit(ow, data, mob, rec, owner, cfg, role);
            } else {
                rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.HOLD;
                double dHoldSq = mob.distanceToSqr(rec.holdX, rec.holdY, rec.holdZ);
                if (dHoldSq > 4.0) {
                    stepMoveWithGate(ow, data, mob, rec.holdX, rec.holdY, rec.holdZ, role.moveSpeed());
                } else {
                    mob.getNavigation().stop();
                }
            }
        }
        if (anyDirty) {
            data.setDirty();
        }
    }

    private static boolean stepFollowOrGateTransit(
            ServerLevel ow, CampaignSavedData data, Mob mob,
            CompanionAndMerchantStore.CompanionRecord rec, ServerPlayer owner,
            CompanionConfig cfg, CompanionConfig.RoleDef role
    ) {
        double dist = Math.sqrt(mob.distanceToSqr(owner));
        if (dist > cfg.followTeleportDistance()) {
            // Do not teleport ground companions into mid-air beside an airborne owner in an aircraft!
            if (owner.isPassenger() && com.starfall.bastion.logistics.VehicleHooks.isAircraft(owner.getVehicle())) {
                rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
                return false;
            }
            Vec3 safePos = findSafeTeleportPos(ow, owner.getX(), owner.getY(), owner.getZ(), 1.8, 1.8);
            mob.teleportTo(ow, safePos.x, safePos.y, safePos.z, Set.of(), mob.getYRot(), mob.getXRot());
            mob.setDeltaMovement(Vec3.ZERO);
            mob.fallDistance = 0.0f;
            rec.x = safePos.x;
            rec.y = safePos.y;
            rec.z = safePos.z;
            rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
            LAST_DIRTY_POS.put(rec.id, new double[]{rec.x, rec.y, rec.z});
            LAST_DIRTY_SYNC_TICK.remove(rec.id);
            data.setDirty();
            return true;
        }
        if (dist > cfg.followStandOffMax()) {
            CompanionTacticsLogic.GateWaypoint gw = CompanionTacticsLogic.evaluateGateTransit(
                    mob.getX(), mob.getZ(), owner.getX(), owner.getZ(), data.getStructureRegistry()
            );
            if (gw.needsGateTransit()) {
                rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.GATE_TRANSIT;
                moveMobToward(mob, gw.x(), gw.y() > 0 ? gw.y() : mob.getY(), gw.z(), role.moveSpeed() * 1.15);
            } else {
                rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
                moveMobToward(mob, owner.getX(), owner.getY(), owner.getZ(), role.moveSpeed() * 1.1);
            }
        } else if (dist < cfg.followStandOffMin()) {
            rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
            mob.getNavigation().stop();
        } else {
            rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
        }
        return false;
    }

    private static void stepMoveWithGate(ServerLevel ow, CampaignSavedData data, Mob mob, double gx, double gy, double gz, double speed) {
        CompanionTacticsLogic.GateWaypoint gw = CompanionTacticsLogic.evaluateGateTransit(
                mob.getX(), mob.getZ(), gx, gz, data.getStructureRegistry()
        );
        if (gw.needsGateTransit()) {
            moveMobToward(mob, gw.x(), gw.y() > 0 ? gw.y() : mob.getY(), gw.z(), speed);
        } else {
            moveMobToward(mob, gx, gy, gz, speed);
        }
    }

    private static void moveMobToward(Mob mob, double tx, double ty, double tz, double speed) {
        boolean navOk = false;
        if (mob instanceof PathfinderMob pm) {
            navOk = pm.getNavigation().moveTo(tx, ty, tz, 1.15);
            if (!navOk) {
                pm.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
            }
        } else {
            mob.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
        }
        // Only apply gentle velocity nudge when pathfinding failed (prevents fighting walls/cliffs/pillars)
        double dx = tx - mob.getX();
        double dz = tz - mob.getZ();
        double len = Math.hypot(dx, dz);
        if (!navOk && len > 0.35) {
            double step = Math.min(speed * 0.65, len);
            Vec3 dm = mob.getDeltaMovement();
            mob.setDeltaMovement(dx / len * step, dm.y, dz / len * step);
            mob.setYRot((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
            mob.setYHeadRot(mob.getYRot());
        }
    }

    // --- Real TaCZ Ballistic Firing (EntityKineticBullet, Zero Block Damage / Zero Friendly Fire) ---

    public static boolean fireTaCZBullet(ServerLevel ow, Mob shooter, Entity target, CompanionConfig.RoleDef role) {
        if (role == null) return false;
        return fireTaCZBulletFaction(
                ow, shooter, target,
                role.gunId(), role.ammoId(),
                role.bulletDamage(), role.bulletSpeed(), role.spreadDeg(),
                role.engageRange(), role.isAntiTank(), role.isMarksman(),
                role.splashRadius(), role.splashDamage(),
                true
        );
    }

    public static boolean fireTaCZBulletFaction(
            ServerLevel ow, Mob shooter, Entity target,
            String gunIdStr, String ammoIdStr,
            float bulletDamage, float bulletSpeed, float spreadDeg,
            double engageRange, boolean isAntiTank, boolean isMarksman,
            double splashRadius, float splashDamage,
            boolean friendlyProj
    ) {
        return fireTaCZBulletFaction(
                ow, (Entity) shooter, target,
                gunIdStr, ammoIdStr, bulletDamage, bulletSpeed, spreadDeg,
                engageRange, isAntiTank, isMarksman, splashRadius, splashDamage, friendlyProj
        );
    }

    public static double resolveCleanBallisticAimY(
            ServerLevel ow, Entity shooter, Entity target, boolean isAntiTank, float bulletSpeed
    ) {
        if (ow == null || shooter == null || target == null) return Double.NaN;
        double sx = shooter.getX();
        double sy = (shooter instanceof LivingEntity le)
                ? (le.getEyeY() - 0.1)
                : (shooter.getY() + shooter.getBbHeight() * 0.85);
        double sz = shooter.getZ();
        Vec3 from = new Vec3(sx, sy, sz);
        double grav = isAntiTank ? 0.015 : 0.01;
        double spd = Math.max(0.5, bulletSpeed);
        double[] ratios = {0.78, 0.90, 0.50};
        for (double ratio : ratios) {
            double aimY = target.getY() + target.getBbHeight() * ratio;
            Vec3 to = new Vec3(target.getX(), aimY, target.getZ());
            if (ow.clip(new net.minecraft.world.level.ClipContext(
                    from, to, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                    net.minecraft.world.level.ClipContext.Fluid.NONE, shooter
            )).getType() != net.minecraft.world.phys.HitResult.Type.MISS) {
                continue;
            }
            double dist = from.distanceTo(to);
            if (dist > 4.0) {
                double tFlight = dist / spd;
                double dyLead = (aimY - sy) + 0.5 * grav * tFlight * tFlight;
                double midX = 0.5 * (sx + target.getX());
                double midZ = 0.5 * (sz + target.getZ());
                double midY = sy + 0.5 * dyLead - 0.125 * grav * tFlight * tFlight;
                Vec3 mid = new Vec3(midX, midY, midZ);
                if (ow.clip(new net.minecraft.world.level.ClipContext(
                        from, mid, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                        net.minecraft.world.level.ClipContext.Fluid.NONE, shooter
                )).getType() != net.minecraft.world.phys.HitResult.Type.MISS) {
                    continue;
                }
                if (ow.clip(new net.minecraft.world.level.ClipContext(
                        mid, to, net.minecraft.world.level.ClipContext.Block.COLLIDER,
                        net.minecraft.world.level.ClipContext.Fluid.NONE, shooter
                )).getType() != net.minecraft.world.phys.HitResult.Type.MISS) {
                    continue;
                }
            }
            return aimY;
        }
        return Double.NaN;
    }

    public static boolean fireTaCZBulletFaction(
            ServerLevel ow, Entity shooter, Entity target,
            String gunIdStr, String ammoIdStr,
            float bulletDamage, float bulletSpeed, float spreadDeg,
            double engageRange, boolean isAntiTank, boolean isMarksman,
            double splashRadius, float splashDamage,
            boolean friendlyProj
    ) {
        if (ow == null || shooter == null || target == null) return false;
        ensureBulletReflection();
        try {
            ResourceLocation gunId = ResourceLocation.parse(gunIdStr);
            ResourceLocation ammoId = ResourceLocation.parse(ammoIdStr);

            double sx = shooter.getX();
            double sy = (shooter instanceof LivingEntity le) ? (le.getEyeY() - 0.1) : (shooter.getY() + shooter.getBbHeight() * 0.85);
            double sz = shooter.getZ();

            double dxRaw = target.getX() - sx;
            double aimY = resolveCleanBallisticAimY(ow, shooter, target, isAntiTank, bulletSpeed);
            if (Double.isNaN(aimY)) {
                return false;
            }
            double dyRaw = aimY - sy;
            double dzRaw = target.getZ() - sz;

            double rawDist = Math.sqrt(dxRaw * dxRaw + dyRaw * dyRaw + dzRaw * dzRaw);
            double grav = isAntiTank ? 0.015 : 0.01;
            double tFlight = rawDist / Math.max(0.5, bulletSpeed);
            double dyLead = dyRaw + 0.5 * grav * tFlight * tFlight;

            double distLead = Math.max(0.1, Math.sqrt(dxRaw * dxRaw + dyLead * dyLead + dzRaw * dzRaw));
            double spreadRad = Math.toRadians(spreadDeg);
            double vx = dxRaw / distLead + (ow.random.nextDouble() - 0.5) * spreadRad;
            double vy = dyLead / distLead + (ow.random.nextDouble() - 0.5) * spreadRad * 0.5;
            double vz = dzRaw / distLead + (ow.random.nextDouble() - 0.5) * spreadRad;
            Vec3 dir = new Vec3(vx, vy, vz).normalize();

            // Advance muzzle 1.15m forward if clear (reduces TaCZ's 5-tick / 2m invisible tracer blind zone)
            double mx = sx + dir.x * 1.15;
            double my = sy + dir.y * 1.15;
            double mz = sz + dir.z * 1.15;
            if (ow.isLoaded(BlockPos.containing(mx, my, mz)) && ow.getBlockState(BlockPos.containing(mx, my, mz)).blocksMotion()) {
                mx = sx;
                my = sy;
                mz = sz;
            }

            EntityKineticBullet bullet = new EntityKineticBullet(EntityKineticBullet.TYPE, ow);
            bullet.setOwner(shooter);
            bullet.setPos(mx, my, mz);
            if (fAmmoId != null) fAmmoId.set(bullet, ammoId);
            if (fGunId != null) fGunId.set(bullet, gunId);
            if (fLife != null) fLife.setInt(bullet, 50);
            if (fSpeed != null) fSpeed.setFloat(bullet, bulletSpeed);
            if (fGravity != null) fGravity.setFloat(bullet, (float) grav);
            if (fFriction != null) fFriction.setFloat(bullet, 0.01f);
            if (fPierce != null) fPierce.setInt(bullet, 0);
            if (fExplosion != null) fExplosion.setBoolean(bullet, false);
            if (fExplosionDestroy != null) fExplosionDestroy.setBoolean(bullet, false);
            // Pure 3D RPG warhead model (do NOT force white tracer streak on rockets!)
            if (fIsTracer != null) fIsTracer.setBoolean(bullet, !isAntiTank);
            if (fStartPos != null) fStartPos.set(bullet, new Vec3(mx, my, mz));
            if (fDistanceAmount != null) fDistanceAmount.setFloat(bullet, (float) engageRange + 16.0f);
            // CRITICAL: EntityKineticBullet(EntityType, Level) leaves headShot == 0.0f (0 damage on headshots!)
            if (fHeadShot != null) fHeadShot.setFloat(bullet, isMarksman ? 1.5f : 1.0f);
            if (fDamageAmount != null) {
                java.util.LinkedList<ExtraDamage.DistanceDamagePair> dmgList = new java.util.LinkedList<>();
                dmgList.add(new ExtraDamage.DistanceDamagePair((float) engageRange + 16.0f, bulletDamage));
                fDamageAmount.set(bullet, dmgList);
            }

            if (friendlyProj) {
                bullet.addTag(TAG_FRIENDLY_PROJ);
                if (isAntiTank) {
                    bullet.addTag(TAG_AT_ROCKET);
                    bullet.addTag(TAG_AT_SPLASH_RADIUS + String.format(Locale.ROOT, "%.2f", splashRadius));
                    bullet.addTag(TAG_AT_SPLASH_DMG + String.format(Locale.ROOT, "%.2f", splashDamage));
                }
            } else {
                bullet.addTag("starfall_enemy_proj");
                if (isAntiTank) {
                    bullet.addTag(TAG_AT_ROCKET_ENEMY);
                    bullet.addTag(TAG_AT_SPLASH_RADIUS + String.format(Locale.ROOT, "%.2f", Math.max(3.5, splashRadius)));
                    bullet.addTag(TAG_AT_SPLASH_DMG + String.format(Locale.ROOT, "%.2f", Math.max(18.0f, splashDamage)));
                }
            }

            // Vanilla shooter facing convention (only on infantry Mobs; vehicles keep road headingYaw!)
            if (shooter instanceof Mob) {
                double horiz = Math.hypot(dxRaw, dzRaw);
                float sYaw = (float) (Math.toDegrees(Math.atan2(dzRaw, dxRaw)) - 90.0);
                float sPitch = (float) (-Math.toDegrees(Math.atan2(dyLead, Math.max(0.01, horiz))));
                shooter.setYRot(sYaw);
                shooter.setYHeadRot(sYaw);
                shooter.setXRot(sPitch);
            }

            // CRITICAL: TaCZ EntityKineticBullet.tick() uses +atan2(vx, vz) & +atan2(vy, horiz)!
            float bYaw = (float) Math.toDegrees(Mth.atan2(dir.x, dir.z));
            float bPitch = (float) Math.toDegrees(Mth.atan2(dir.y, Math.max(1e-4, Math.hypot(dir.x, dir.z))));
            bullet.setYRot(bYaw);
            bullet.setXRot(bPitch);
            bullet.yRotO = bYaw;
            bullet.xRotO = bPitch;
            bullet.setDeltaMovement(dir.scale(bulletSpeed));

            boolean spawned = ow.addFreshEntity(bullet);
            if (spawned) {
                ow.sendParticles(ParticleTypes.SMOKE, mx, my, mz, 2, 0.06, 0.06, 0.06, 0.02);
                ow.sendParticles(ParticleTypes.FLAME, mx, my, mz, 1, 0.03, 0.03, 0.03, 0.01);
                ow.playSound(null, mx, my, mz,
                        isAntiTank ? SoundEvents.FIREWORK_ROCKET_LAUNCH
                                : (isMarksman ? SoundEvents.GENERIC_EXPLODE.value() : SoundEvents.ARROW_SHOOT),
                        friendlyProj ? SoundSource.PLAYERS : SoundSource.HOSTILE,
                        isAntiTank ? 0.95f : (isMarksman ? 0.35f : 0.45f),
                        isAntiTank ? 0.85f : (isMarksman ? 0.65f : (friendlyProj ? 1.55f : 1.25f)));
            }
            return spawned;
        } catch (Throwable t) {
            LOGGER.warn("[StarfallCompanion] fireTaCZBulletFaction failed for {}: {}", gunIdStr, t.toString());
            return false;
        }
    }

    private static boolean tryMedicIdleHeal(ServerLevel ow, Mob medic, CompanionConfig cfg) {
        double r = cfg.medicAuraHealRadius();
        boolean healedAny = false;
        AABB box = medic.getBoundingBox().inflate(r);
        for (LivingEntity le : ow.getEntitiesOfClass(LivingEntity.class, box, e -> {
            if (!e.isAlive() || !isFriendlyEntity(e)) return false;
            if (BaseMerchantService.isMerchantEntity(e)) return false;
            if (e instanceof ServerPlayer sp && DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) return false;
            if (e.getTags().contains("starfall_empl_entity") || e.getTags().contains("starfall_tacz_turret")) return false;
            ResourceLocation k = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
            return k == null || !"tacz_turrets".equals(k.getNamespace());
        })) {
            if (le.getHealth() < le.getMaxHealth() - 0.5f) {
                le.heal(cfg.medicAuraHealAmount());
                ow.sendParticles(ParticleTypes.HAPPY_VILLAGER, le.getX(), le.getY() + 1.0, le.getZ(), 2, 0.25, 0.25, 0.25, 0.02);
                healedAny = true;
            }
        }
        return healedAny;
    }

    private static boolean trySapperAutoRepair(ServerLevel ow, Mob sapper, CompanionConfig cfg) {
        double r = cfg.sapperRepairRadius();
        AABB box = sapper.getBoundingBox().inflate(r);
        for (Entity e : ow.getEntities(sapper, box)) {
            if (!e.isAlive()) continue;
            if (!isFriendlyEntity(e) || MffsAllyFilter.isExplicitEnemy(e)) continue;
            if (e instanceof VehicleEntity ve) {
                if (ve.isWreck()) continue;
                if (ve.getHealth() < ve.getMaxHealth() - 0.5f) {
                    ve.setHealth(Math.min(ve.getMaxHealth(), ve.getHealth() + cfg.sapperRepairHp()));
                    ow.sendParticles(ParticleTypes.ELECTRIC_SPARK, ve.getX(), ve.getY() + 1.0, ve.getZ(), 3, 0.35, 0.25, 0.35, 0.02);
                    return true;
                }
            } else if (e instanceof LivingEntity le && e.getTags().contains("starfall_empl_entity")) {
                if (le.getHealth() < le.getMaxHealth() - 0.5f) {
                    le.setHealth(Math.min(le.getMaxHealth(), le.getHealth() + cfg.sapperRepairHp()));
                    return true;
                }
            }
        }
        return false;
    }

    private static CompanionTacticsLogic.TargetCandidate scanBestHostile(ServerLevel ow, Mob comp, CompanionConfig.RoleDef role) {
        AABB box = comp.getBoundingBox().inflate(role.engageRange());
        List<Entity> list = ow.getEntities(comp, box, e -> e.isAlive() && e != comp && (e instanceof LivingEntity || e instanceof VehicleEntity));
        List<CompanionTacticsLogic.TargetCandidate> cands = new ArrayList<>();
        for (Entity ent : list) {
            if (!isHostileTarget(ent)) continue;
            boolean friendly = isFriendlyEntity(ent);
            boolean los = !Double.isNaN(resolveCleanBallisticAimY(ow, comp, ent, role.isAntiTank(), role.bulletSpeed()));
            double hp = 40.0;
            double maxHp = 40.0;
            double armor = 0.0;
            if (ent instanceof LivingEntity le) {
                hp = le.getHealth();
                maxHp = le.getMaxHealth();
                armor = le.getArmorValue();
            } else if (ent instanceof VehicleEntity ve) {
                if (ve.isWreck()) continue;
                hp = ve.getHealth();
                maxHp = ve.getMaxHealth();
                armor = 25.0; // Prioritize armored enemy vehicles for AT role
            }
            cands.add(new CompanionTacticsLogic.TargetCandidate(
                    ent.getUUID().toString(), ent.getX(), ent.getY(), ent.getZ(),
                    hp, maxHp, armor, true, friendly, los
            ));
        }
        return CompanionTacticsLogic.selectCombatTarget(cands, role, comp.getX(), comp.getY(), comp.getZ());
    }

    private static Entity findHostileEntityById(ServerLevel ow, Mob comp, double range, String uuidStr) {
        try {
            Entity e = ow.getEntity(UUID.fromString(uuidStr));
            if (e != null && e.isAlive()) return e;
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    public static boolean isHostileTarget(Entity e) {
        if (e == null || isFriendlyEntity(e)) return false;
        if (e.getTags().contains("starfall_warfront_driver")) return false;
        return MffsAllyFilter.isExplicitEnemy(e);
    }

    private static BlockPos findHalfCoverSpot(ServerLevel ow, Mob mob, double tx, double tz, int radius, CompanionConfig.RoleDef role) {
        BlockPos base = mob.blockPosition();
        List<CompanionTacticsLogic.CoverCandidate> cands = new ArrayList<>();
        double dx = tx - mob.getX();
        double dz = tz - mob.getZ();
        double len = Math.max(0.1, Math.hypot(dx, dz));
        int stepX = (int) Math.round(dx / len);
        int stepZ = (int) Math.round(dz / len);

        for (int ox = -radius; ox <= radius; ox += 2) {
            for (int oz = -radius; oz <= radius; oz += 2) {
                BlockPos p = base.offset(ox, 0, oz);
                if (!ow.isLoaded(p)) continue;
                boolean solidFloor = ow.getBlockState(p.below()).isSolid();
                boolean headroom = !ow.getBlockState(p).isSolid() && !ow.getBlockState(p.above()).isSolid();
                if (!solidFloor || !headroom) continue;
                BlockPos towardThreat = p.offset(stepX, 0, stepZ);
                BlockState coverBlock = ow.getBlockState(towardThreat);
                BlockState aboveCover = ow.getBlockState(towardThreat.above());
                boolean halfCover = coverBlock.isSolid() && !aboveCover.isSolid();
                if (halfCover && !CACHED_COVER_SPOT.containsValue(p)) {
                    cands.add(new CompanionTacticsLogic.CoverCandidate(p.getX(), p.getY(), p.getZ(), true, true, true));
                }
            }
        }
        CompanionTacticsLogic.CoverCandidate best = CompanionTacticsLogic.selectBestCoverPos(
                cands, mob.getX(), mob.getZ(), tx, tz, role.minPreferredRange(), role.engageRange()
        );
        return best == null ? null : new BlockPos(best.x(), best.y(), best.z());
    }

    private static List<CompanionTacticsLogic.MovingTruck> collectMovingConvoyTrucks(ServerLevel ow, CampaignSavedData data) {
        var convoys = data.getLogisticsStore().allConvoys();
        if (convoys.isEmpty()) return List.of();
        List<CompanionTacticsLogic.MovingTruck> out = new ArrayList<>();
        for (var c : convoys) {
            // SupplyConvoyManager.applyKinematicsToEntity zeroes entity deltaMovement every tick,
            // so read authoritative speed & heading directly from ConvoyMissionRecord!
            double absSpeed = Math.abs(c.currentSpeed);
            if (absSpeed < 0.02) continue;
            if (c.vehicleUuid == null || c.vehicleUuid.isBlank()) continue;
            UUID vu = parseUuid(c.vehicleUuid);
            if (vu == null) continue;
            Entity e = ow.getEntity(vu);
            if (e instanceof ConvoyVehicleAccess acc && acc.starfall$isConvoyControlled() && e.isAlive()) {
                double yawRad = Math.toRadians(c.headingYaw);
                boolean rev = c.reversing
                        || c.state == com.starfall.bastion.logistics.LogisticsStore.ConvoyFsmState.REVERSING
                        || (c.state == com.starfall.bastion.logistics.LogisticsStore.ConvoyFsmState.THREE_POINT_TURN && c.turnPhase == 1)
                        || ((c.state == com.starfall.bastion.logistics.LogisticsStore.ConvoyFsmState.TRANSIT_HQ_IN
                                || c.state == com.starfall.bastion.logistics.LogisticsStore.ConvoyFsmState.TRANSIT_HQ_OUT) && c.turnPhase == -1);
                double sign = rev ? -1.0 : 1.0;
                double fx = -Math.sin(yawRad) * sign;
                double fz = Math.cos(yawRad) * sign;
                out.add(new CompanionTacticsLogic.MovingTruck(e.getX(), e.getY(), e.getZ(), fx, fz, absSpeed));
            }
        }
        return out;
    }

    private static Vec3 findSafeTeleportPos(ServerLevel ow, double ox, double oy, double oz, double prefDx, double prefDz) {
        double[][] offsets = {
                {prefDx, prefDz}, {1.8, 0.0}, {-1.8, 0.0}, {0.0, 1.8}, {0.0, -1.8},
                {1.5, 1.5}, {-1.5, 1.5}, {1.5, -1.5}, {-1.5, -1.5}, {0.0, 0.0}
        };
        for (double[] off : offsets) {
            double tx = ox + off[0];
            double tz = oz + off[1];
            for (int dy = 0; dy <= 2; dy++) {
                for (int sign : (dy == 0 ? new int[]{1} : new int[]{1, -1})) {
                    int ty = (int) Math.floor(oy) + dy * sign;
                    BlockPos feet = new BlockPos((int) Math.floor(tx), ty, (int) Math.floor(tz));
                    if (!ow.isLoaded(feet)) continue;
                    if (ow.getBlockState(feet.below()).isSolid()
                            && !ow.getBlockState(feet).isSolid()
                            && !ow.getBlockState(feet.above()).isSolid()
                            && ow.getFluidState(feet).isEmpty()
                            && ow.getFluidState(feet.above()).isEmpty()) {
                        return new Vec3(tx, ty, tz);
                    }
                }
            }
        }
        return new Vec3(ox, oy, oz);
    }

    private static ServerPlayer resolveOwner(MinecraftServer srv, String uuidStr) {
        UUID u = parseUuid(uuidStr);
        return u == null ? null : srv.getPlayerList().getPlayer(u);
    }

    private static UUID parseUuid(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static void setBaseAttr(AttributeInstance inst, double val) {
        if (inst != null) inst.setBaseValue(val);
    }

    private static String shortRoleZh(String roleId) {
        return switch (roleId == null ? "" : roleId) {
            case "rifleman" -> "步槍";
            case "sapper" -> "工兵";
            case "heavy" -> "重裝";
            case "medic" -> "醫療";
            case "marksman" -> "射手";
            case "at" -> "反甲";
            default -> "衛隊";
        };
    }

    // --- Event Guards: Zero Friendly Fire, Safe AT Splash, Zero Loot, Right-Click Toggle ---

    private static boolean isAnyAtRocket(Entity proj) {
        if (proj == null) return false;
        var tags = proj.getTags();
        return tags.contains(TAG_AT_ROCKET) || tags.contains(TAG_AT_ROCKET_ENEMY);
    }

    public static void onProjectileImpact(ProjectileImpactEvent event) {
        if (!(event.getEntity() instanceof Projectile proj)) return;
        if (!isAnyAtRocket(proj)) return;
        if (!(proj.level() instanceof ServerLevel ow)) return;
        triggerSafeAtRocketSplash(ow, proj, proj.getX(), proj.getY(), proj.getZ());
    }

    public static void onAmmoHitBlock(AmmoHitBlockEvent event) {
        EntityKineticBullet bullet = event.getAmmo();
        if (!isAnyAtRocket(bullet)) return;
        if (!(event.getLevel() instanceof ServerLevel ow)) return;
        Vec3 loc = event.getHitResult() != null ? event.getHitResult().getLocation() : bullet.position();
        triggerSafeAtRocketSplash(ow, bullet, loc.x, loc.y, loc.z);
    }

    private static Entity unwrapPartEntity(Entity e) {
        while (e instanceof net.neoforged.neoforge.entity.PartEntity<?> pe && pe.getParent() != null) {
            e = pe.getParent();
        }
        return e;
    }

    public static void onEntityHurtByGunPre(EntityHurtByGunEvent.Pre event) {
        Entity hurt = unwrapPartEntity(event.getHurtEntity());
        Entity bullet = event.getBullet();
        Entity attacker = event.getAttacker();
        boolean fromFriendlyProj = bullet != null && bullet.getTags().contains(TAG_FRIENDLY_PROJ);
        boolean fromCompanion = isCompanionEntity(attacker) || fromFriendlyProj;
        boolean hurtFriendly = isFriendlyEntity(hurt);
        if (fromCompanion && hurtFriendly) {
            event.setBaseAmount(0.0f);
            event.setCanceled(true);
            return;
        }
        if (isCompanionEntity(hurt) && (attacker instanceof Player || isFriendlyEntity(attacker) || fromFriendlyProj)) {
            event.setBaseAmount(0.0f);
            event.setCanceled(true);
        }
    }

    /**
     * TaCZ EntityKineticBullet only posts EntityHurtByGunEvent.Post / EntityKillByGunEvent for LivingEntity targets.
     * SuperbWarfare VehicleEntity extends Entity (not LivingEntity), so fire AT rocket splash at LOW priority on Pre!
     */
    public static void onEntityHurtByGunPreVehicleSplash(EntityHurtByGunEvent.Pre event) {
        if (event.isCanceled()) return;
        Entity bullet = event.getBullet();
        if (!isAnyAtRocket(bullet)) return;
        Entity hurt = unwrapPartEntity(event.getHurtEntity());
        if (hurt == null || hurt instanceof LivingEntity) return;
        boolean enemyRocket = bullet.getTags().contains(TAG_AT_ROCKET_ENEMY);
        if (!enemyRocket && (isFriendlyEntity(hurt) || !isHostileTarget(hurt))) return;
        if (enemyRocket && MffsAllyFilter.isExplicitEnemy(hurt)) return;
        if (hurt.level() instanceof ServerLevel ow) {
            triggerSafeAtRocketSplash(ow, bullet, hurt.getX(), hurt.getY() + hurt.getBbHeight() * 0.5, hurt.getZ());
        }
    }

    public static void onEntityHurtByGunPost(EntityHurtByGunEvent.Post event) {
        Entity bullet = event.getBullet();
        if (!isAnyAtRocket(bullet)) return;
        Entity hurt = event.getHurtEntity();
        if (hurt != null && hurt.level() instanceof ServerLevel ow) {
            triggerSafeAtRocketSplash(ow, bullet, hurt.getX(), hurt.getY() + hurt.getBbHeight() * 0.5, hurt.getZ());
        }
    }

    public static void onEntityKillByGun(EntityKillByGunEvent event) {
        Entity bullet = event.getBullet();
        if (!isAnyAtRocket(bullet)) return;
        Entity killed = event.getKilledEntity();
        if (killed != null && killed.level() instanceof ServerLevel ow) {
            triggerSafeAtRocketSplash(ow, bullet, killed.getX(), killed.getY() + killed.getBbHeight() * 0.5, killed.getZ());
        }
    }

    public static void triggerSafeAtRocketSplash(ServerLevel ow, Entity proj, double x, double y, double z) {
        if (proj.getTags().contains("starfall_at_splashed")) return;
        proj.addTag("starfall_at_splashed");
        boolean enemyRocket = proj.getTags().contains(TAG_AT_ROCKET_ENEMY);
        double rad = 4.5;
        float dmg = 20.0f;
        for (String t : proj.getTags()) {
            if (t.startsWith(TAG_AT_SPLASH_RADIUS)) {
                try { rad = Double.parseDouble(t.substring(TAG_AT_SPLASH_RADIUS.length())); } catch (NumberFormatException ignored) {}
            } else if (t.startsWith(TAG_AT_SPLASH_DMG)) {
                try { dmg = Float.parseFloat(t.substring(TAG_AT_SPLASH_DMG.length())); } catch (NumberFormatException ignored) {}
            }
        }
        // Faction-aware spherical splash damage, ZERO block destruction, ZERO friendly fire
        AABB box = new AABB(x - rad, y - rad, z - rad, x + rad, y + rad, z + rad);
        double radSq = rad * rad;
        Entity owner = proj instanceof Projectile p ? p.getOwner() : null;
        for (Entity ent : ow.getEntities(proj, box, Entity::isAlive)) {
            if (enemyRocket) {
                if (MffsAllyFilter.isExplicitEnemy(ent)
                        || BaseMerchantService.isMerchantEntity(ent)
                        || SupplyConvoyManager.isConvoyCrew(ent)
                        || ent.getTags().contains("starfall_warfront_driver")) {
                    continue;
                }
                if (!(ent instanceof Player || isFriendlyEntity(ent) || ent instanceof VehicleEntity)) {
                    continue;
                }
            } else {
                if (isFriendlyEntity(ent) || !isHostileTarget(ent)) continue;
            }
            if (ent instanceof VehicleEntity ve && ve.isWreck()) continue;
            AABB eb = ent.getBoundingBox();
            double cx = Math.max(eb.minX, Math.min(x, eb.maxX));
            double cy = Math.max(eb.minY, Math.min(y, eb.maxY));
            double cz = Math.max(eb.minZ, Math.min(z, eb.maxZ));
            double dx = cx - x, dy = cy - y, dz = cz - z;
            if (dx * dx + dy * dy + dz * dz > radSq) continue;
            if (owner instanceof LivingEntity shooter) {
                ent.hurt(ow.damageSources().mobAttack(shooter), dmg);
            } else {
                ent.hurt(ow.damageSources().explosion(null, null), dmg);
            }
        }
        ow.sendParticles(ParticleTypes.EXPLOSION_EMITTER, x, y, z, 1, 0.15, 0.15, 0.15, 0.0);
        ow.sendParticles(ParticleTypes.LARGE_SMOKE, x, y, z, 12, 0.8, 0.5, 0.8, 0.04);
        ow.sendParticles(ParticleTypes.LAVA, x, y, z, 6, 0.4, 0.3, 0.4, 0.05);
        ow.playSound(null, x, y, z, SoundEvents.GENERIC_EXPLODE.value(),
                enemyRocket ? SoundSource.HOSTILE : SoundSource.PLAYERS, 1.2f, 0.85f);
        proj.discard();
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        Entity indirect = event.getExplosion().getIndirectSourceEntity();
        Entity direct = event.getExplosion().getDirectSourceEntity();
        boolean fromCompanion = isCompanionEntity(indirect) || isCompanionEntity(direct)
                || (direct != null && direct.getTags().contains(TAG_FRIENDLY_PROJ));
        if (fromCompanion) {
            event.getAffectedBlocks().clear();
            event.getAffectedEntities().removeIf(CompanionAiService::isFriendlyEntity);
        }
    }

    public static void onAttackEntity(AttackEntityEvent event) {
        if (isCompanionEntity(event.getTarget()) && event.getEntity() instanceof Player) {
            event.setCanceled(true);
        }
    }

    public static void onLivingDamagePre(LivingDamageEvent.Pre event) {
        LivingEntity victim = event.getEntity();
        Entity attacker = event.getSource().getEntity();
        Entity direct = event.getSource().getDirectEntity();

        boolean fromFriendlyProj = (direct != null && direct.getTags().contains(TAG_FRIENDLY_PROJ))
                || (direct instanceof Projectile dp && isFriendlyEntity(dp.getOwner()));
        boolean fromCompanion = isCompanionEntity(attacker) || isCompanionEntity(direct) || fromFriendlyProj;
        boolean victimIsCompanion = isCompanionEntity(victim);

        // 100% zero friendly fire: companion/friendly_proj -> any friendly OR player/friendly -> companion
        if (fromCompanion && isFriendlyEntity(victim)) {
            event.setNewDamage(0.0f);
            return;
        }
        if (victimIsCompanion && (attacker instanceof Player || isFriendlyEntity(attacker) || fromFriendlyProj)) {
            event.setNewDamage(0.0f);
        }
    }

    public static void onLivingDrops(LivingDropsEvent event) {
        if (isCompanionEntity(event.getEntity())) {
            event.getDrops().clear();
            event.setCanceled(true);
        }
    }

    public static void onLivingDeath(LivingDeathEvent event) {
        Entity e = event.getEntity();
        if (!isCompanionEntity(e) || !(e.level() instanceof ServerLevel ow)) return;
        String cid = extractCompanionId(e);
        if (cid == null) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        CompanionAndMerchantStore.CompanionRecord rec = data.getCompanionStore().getCompanion(cid);
        if (rec != null) {
            rec.alive = false;
            evictCompanionCaches(cid);
            data.getCompanionStore().removeCompanion(cid);
            data.setDirty();
            ServerPlayer owner = resolveOwner(ow.getServer(), rec.ownerUuid);
            if (owner != null) {
                owner.sendSystemMessage(Component.literal("§c[隨從陣亡] §f" + shortRoleZh(rec.roleId) + " [" + rec.id + "] 已陣亡除名（可重募或 core_zero 黎明回溯還原）。"));
            }
        }
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (!isCompanionEntity(event.getTarget())) return;
        // ALWAYS block EasyNPC config/dialog UI on both client & server!
        event.setCancellationResult(InteractionResult.CONSUME);
        event.setCanceled(true);
        if (event.getLevel().isClientSide()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        handleCompanionInteract(sp, event.getTarget(), event.getHand());
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!isCompanionEntity(event.getTarget())) return;
        // ALWAYS block EasyNPC config/dialog UI!
        event.setCancellationResult(InteractionResult.CONSUME);
        event.setCanceled(true);
        if (event.getLevel().isClientSide()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        handleCompanionInteract(sp, event.getTarget(), event.getHand());
    }

    private static void handleCompanionInteract(ServerPlayer sp, Entity target, InteractionHand hand) {
        long now = sp.getServer().overworld().getGameTime();
        Long prev = LAST_COMPANION_INTERACT_TICK.get(sp.getUUID());
        if (prev != null && prev == now) return;

        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) {
            return;
        }
        // Check downed self-revive injector on EITHER hand (including OFF_HAND when MAIN_HAND fires first!)
        if (data.getDownedLogic().isDowned(sp.getUUID())) {
            ItemStack held = sp.getItemInHand(hand);
            if (held.is(com.starfall.bastion.registry.StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                LAST_COMPANION_INTERACT_TICK.put(sp.getUUID(), now);
                DownedAndRelicManager.tryUseSelfReviveInjector(sp, held);
            } else if (hand == InteractionHand.MAIN_HAND
                    && sp.getOffhandItem().is(com.starfall.bastion.registry.StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                LAST_COMPANION_INTERACT_TICK.put(sp.getUUID(), now);
                DownedAndRelicManager.tryUseSelfReviveInjector(sp, sp.getOffhandItem());
            }
            return;
        }
        if (hand != InteractionHand.MAIN_HAND) return;

        String cid = extractCompanionId(target);
        if (cid == null) return;
        CompanionAndMerchantStore.CompanionRecord rec = data.getCompanionStore().getCompanion(cid);
        if (rec == null) return;

        LAST_COMPANION_INTERACT_TICK.put(sp.getUUID(), now);
        if (!sp.getUUID().toString().equalsIgnoreCase(rec.ownerUuid)) {
            sp.sendSystemMessage(Component.literal("§e[隨從] §f此單位隸屬 " + rec.ownerName + "。"));
            return;
        }
        if (sp.isShiftKeyDown()) {
            CompanionConfig.RoleDef role = StarfallConfig.get().companions().role(rec.roleId);
            sp.sendSystemMessage(Component.literal(String.format(
                    "§b[隨從狀態] §f%s [%s] | 指令: %s | FSM: %s | HP: %.0f/%.0f | 彈匣: %d/%d",
                    role != null ? role.label() : rec.roleId, rec.id,
                    rec.order.name(), rec.fsmState.name(),
                    rec.hp, rec.maxHp, rec.ammoInMag, role != null ? role.magSize() : 30
            )));
            return;
        }
        // Normal right-click toggles FOLLOW <-> HOLD
        if (rec.order == CompanionAndMerchantStore.CompanionOrder.FOLLOW) {
            rec.order = CompanionAndMerchantStore.CompanionOrder.HOLD;
            rec.holdX = target.getX();
            rec.holdY = target.getY();
            rec.holdZ = target.getZ();
            rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.HOLD;
            sp.sendSystemMessage(Component.literal("§e[隨從指令] §f" + rec.id + " 已切換為：定點駐守 (HOLD)"));
        } else {
            rec.order = CompanionAndMerchantStore.CompanionOrder.FOLLOW;
            rec.fsmState = CompanionAndMerchantStore.CompanionFsmState.FOLLOW;
            sp.sendSystemMessage(Component.literal("§a[隨從指令] §f" + rec.id + " 已切換為：跟隨護衛 (FOLLOW)"));
        }
        data.setDirty();
    }
}
