package com.starfall.bastion.defense;

import com.entropy.tacz_turrets.turret.PlayerTargeting;
import com.entropy.tacz_turrets.turret.TurretEnableType;
import com.entropy.tacz_turrets.turret.TurretType;
import com.entropy.tacz_turrets.util.TurretAllies;
import com.entropy.tacz_turrets.util.TurretEnergyStorage;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime manager for Phase 4 TaCZ automated sentry turrets (`tacz_turrets`).
 * Uses cached reflection for TurretEntity calls so compilation does not require jar-in-jar SmartBrainLib.
 * - HQ powered -> infinite ammo & zero micro-maintenance.
 * - Outpost !isStarved() + HQ powered -> infinite ammo.
 * - Outpost isStarved() + HQ powered -> finite reserve countdown (30 shots default), then ALWAYS_OFF until resupplied.
 * - HQ blackout / shed -> ALWAYS_OFF + drain energy.
 * - Strict zero friendly fire (TurretAllies sync + PlayerTargeting.NEVER + target filter) & anti-tamper zero drops.
 */
public final class TaczTurretService {
    private static final ResourceLocation TURRET_ENTITY_ID = ResourceLocation.parse("tacz_turrets:turret");
    private static final Map<UUID, Integer> LAST_SHOT_TRACKER = new ConcurrentHashMap<>();

    private static volatile boolean reflectionInit = false;
    private static volatile Class<?> TURRET_CLASS = null;
    private static volatile Field LAST_SHOT_FIELD = null;
    private static volatile Field OWNER_FIELD = null;
    private static volatile Method M_SET_TYPE = null;
    private static volatile Method M_SET_PLAYER_TARGETING = null;
    private static volatile Method M_SET_ENABLE_TYPE = null;
    private static volatile Method M_SET_INFINITE_AMMO = null;
    private static volatile Method M_SET_GUN_STACK = null;
    private static volatile Method M_GET_ENERGY_STORAGE = null;

    private TaczTurretService() {}

    public static void resetRuntime() {
        LAST_SHOT_TRACKER.clear();
    }

    private static void ensureReflection() {
        if (reflectionInit) return;
        reflectionInit = true;
        try {
            Class<?> cls = Class.forName("com.entropy.tacz_turrets.turret.TurretEntity");
            TURRET_CLASS = cls;
            M_SET_TYPE = cls.getMethod("setTurretType", TurretType.class);
            M_SET_PLAYER_TARGETING = cls.getMethod("setPlayerTargeting", PlayerTargeting.class);
            M_SET_ENABLE_TYPE = cls.getMethod("setEnableType", TurretEnableType.class);
            M_SET_INFINITE_AMMO = cls.getMethod("setInfiniteAmmo", boolean.class);
            M_SET_GUN_STACK = cls.getMethod("setGunStack", ItemStack.class);
            M_GET_ENERGY_STORAGE = cls.getMethod("getEnergyStorage");
            OWNER_FIELD = cls.getField("owner");
            LAST_SHOT_FIELD = cls.getDeclaredField("lastShotTick");
            LAST_SHOT_FIELD.setAccessible(true);
        } catch (Throwable ignored) {
        }
    }

    public static boolean isTurretEntity(Entity e) {
        if (e == null) return false;
        ensureReflection();
        if (TURRET_CLASS != null && TURRET_CLASS.isInstance(e)) return true;
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        return key != null && "tacz_turrets".equals(key.getNamespace());
    }

    public static boolean isManagedTurret(Entity e) {
        return isTurretEntity(e) && !e.getTags().contains("starfall_enemy_turret");
    }

    private static void invokeVoid(Method m, Object target, Object... args) {
        if (m == null || target == null) return;
        try {
            m.invoke(target, args);
        } catch (Throwable ignored) {
        }
    }

    private static UUID getOwnerUuid(Entity te) {
        if (OWNER_FIELD == null || te == null) return null;
        try {
            Object v = OWNER_FIELD.get(te);
            return (v instanceof UUID u) ? u : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static TurretEnergyStorage getEnergyStorage(Entity te) {
        if (M_GET_ENERGY_STORAGE == null || te == null) return null;
        try {
            Object v = M_GET_ENERGY_STORAGE.invoke(te);
            return (v instanceof TurretEnergyStorage tes) ? tes : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static DefenseStore.TaczTurretRecord deployTurret(
            ServerLevel ow,
            CampaignSavedData data,
            DefenseConfig cfg,
            String ownerZone,
            double x,
            double y,
            double z,
            String gunId
    ) {
        ensureReflection();
        String zone = (ownerZone == null || ownerZone.isBlank()) ? "hq" : ownerZone.trim();
        DefenseStore store = data.getDefenseStore();

        int maxCap;
        if ("hq".equalsIgnoreCase(zone)) {
            zone = "hq";
            maxCap = cfg.taczMaxHqCount(Math.max(0, store.getPower().reactorTier));
        } else {
            StructureRegistry.StructureEntry opEntry = data.getStructureRegistry().get(zone);
            if (opEntry == null || opEntry.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                return null; // Reject arbitrary unknown ownerZone strings (prevents cap/starvation bypass)
            }
            LogisticsStore.OutpostLogisticsState op = data.getLogisticsStore().getOutpost(zone);
            int opTier = op != null ? op.tier : Math.max(1, opEntry.tier());
            maxCap = cfg.taczMaxPerOutpost(Math.max(1, opTier));
        }
        int existingInZone = 0;
        for (DefenseStore.TaczTurretRecord r : store.allTaczTurrets()) {
            if (zone.equalsIgnoreCase(r.ownerZone)) existingInZone++;
        }
        if (existingInZone >= maxCap) {
            return null;
        }

        String effectiveGun = (gunId == null || gunId.isBlank()) ? cfg.taczDefaultGunId() : gunId.trim();
        if (!effectiveGun.startsWith("tacz:")) {
            effectiveGun = cfg.taczDefaultGunId();
        }

        EntityType<?> et = BuiltInRegistries.ENTITY_TYPE.getOptional(TURRET_ENTITY_ID).orElse(null);
        if (et == null) return null;
        Entity raw = et.create(ow);
        if (!(raw instanceof Mob mob) || !isTurretEntity(raw)) return null;

        mob.moveTo(x, y, z, 0.0f, 0.0f);
        invokeVoid(M_SET_TYPE, mob, TurretType.MODERN);
        invokeVoid(M_SET_PLAYER_TARGETING, mob, PlayerTargeting.NEVER);
        invokeVoid(M_SET_ENABLE_TYPE, mob, TurretEnableType.ALWAYS_OFF);
        invokeVoid(M_SET_INFINITE_AMMO, mob, false);
        mob.setInvulnerable(true);
        mob.setPersistenceRequired();
        mob.addTag("starfall_tacz_turret");
        mob.addTag("starfall_friendly_defender");
        mob.addTag("starfall_tacz_deploying");

        configureGun(mob, effectiveGun);
        assignAllyTeam(ow, mob);

        // Register BEFORE addFreshEntity so synchronous EntityJoinLevelEvent NEVER duplicates this turret!
        DefenseStore.TaczTurretRecord rec = new DefenseStore.TaczTurretRecord(store.allocateTaczTurretId());
        rec.entityUuid = mob.getUUID().toString();
        rec.ownerZone = zone;
        rec.gunId = effectiveGun;
        rec.x = x;
        rec.y = y;
        rec.z = z;
        rec.active = true;
        rec.starvedReserveShotsRemaining = cfg.taczStarvedReserveShots();
        rec.createdDay = Math.max(1, data.getDayNumber());
        store.putTaczTurret(rec);
        try {
            if (!ow.addFreshEntity(mob)) {
                store.removeTaczTurret(rec.turretId);
                return null;
            }
        } finally {
            mob.removeTag("starfall_tacz_deploying");
        }
        data.setDirty();
        return rec;
    }

    public static boolean respawnMissingTurret(ServerLevel ow, DefenseStore store, DefenseStore.TaczTurretRecord rec, DefenseConfig cfg) {
        if (ow == null || rec == null) return false;
        BlockPos bp = BlockPos.containing(rec.x, rec.y, rec.z);
        if (!ow.areEntitiesLoaded(ChunkPos.asLong(bp))) return false;
        ensureReflection();

        String effectiveGun = (rec.gunId == null || rec.gunId.isBlank() || !rec.gunId.startsWith("tacz:"))
                ? cfg.taczDefaultGunId()
                : rec.gunId;

        EntityType<?> et = BuiltInRegistries.ENTITY_TYPE.getOptional(TURRET_ENTITY_ID).orElse(null);
        if (et == null) return false;
        Entity raw = et.create(ow);
        if (!(raw instanceof Mob mob) || !isTurretEntity(raw)) return false;

        mob.moveTo(rec.x, rec.y, rec.z, 0.0f, 0.0f);
        invokeVoid(M_SET_TYPE, mob, TurretType.MODERN);
        invokeVoid(M_SET_PLAYER_TARGETING, mob, PlayerTargeting.NEVER);
        invokeVoid(M_SET_ENABLE_TYPE, mob, TurretEnableType.ALWAYS_OFF);
        invokeVoid(M_SET_INFINITE_AMMO, mob, false);
        mob.setInvulnerable(true);
        mob.setPersistenceRequired();
        mob.addTag("starfall_tacz_turret");
        mob.addTag("starfall_friendly_defender");
        mob.addTag("starfall_tacz_deploying");

        configureGun(mob, effectiveGun);
        assignAllyTeam(ow, mob);

        String oldUuid = rec.entityUuid;
        if (oldUuid != null && !oldUuid.isBlank()) {
            try {
                LAST_SHOT_TRACKER.remove(UUID.fromString(oldUuid));
            } catch (IllegalArgumentException ignored) {
            }
        }
        rec.entityUuid = mob.getUUID().toString();
        rec.needsRespawn = false;
        try {
            if (!ow.addFreshEntity(mob)) {
                rec.entityUuid = oldUuid;
                rec.needsRespawn = true;
                return false;
            }
            if (oldUuid != null && !oldUuid.isBlank() && !oldUuid.equals(rec.entityUuid) && store != null) {
                store.addPendingDiscardTaczUuid(oldUuid);
            }
        } finally {
            mob.removeTag("starfall_tacz_deploying");
        }
        return true;
    }

    public static void ensureDawnTurretsPresent(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg) {
        if (ow == null || data == null || cfg == null) return;
        for (DefenseStore.TaczTurretRecord rec : data.getDefenseStore().allTaczTurrets()) {
            if (findEntity(ow, rec) != null) {
                rec.needsRespawn = false;
                continue;
            }
            if (ow.areEntitiesLoaded(ChunkPos.asLong(BlockPos.containing(rec.x, rec.y, rec.z)))) {
                respawnMissingTurret(ow, data.getDefenseStore(), rec, cfg);
            } else {
                rec.needsRespawn = true;
            }
        }
    }

    public static boolean reclaimTurret(ServerLevel ow, CampaignSavedData data, String turretId) {
        ensureReflection();
        DefenseStore.TaczTurretRecord rec = data.getDefenseStore().removeTaczTurret(turretId);
        if (rec == null) return false;
        if (rec.entityUuid != null && !rec.entityUuid.isBlank()) {
            try {
                LAST_SHOT_TRACKER.remove(UUID.fromString(rec.entityUuid));
            } catch (IllegalArgumentException ignored) {
            }
        }
        Entity e = findEntity(ow, rec);
        if (e != null) {
            if (isTurretEntity(e)) {
                invokeVoid(M_SET_GUN_STACK, e, ItemStack.EMPTY);
            }
            e.discard();
        } else if (rec.entityUuid != null && !rec.entityUuid.isBlank()) {
            // Unloaded chunk: record pending discard so it is purged instead of resurrected when loaded later
            data.getDefenseStore().addPendingDiscardTaczUuid(rec.entityUuid);
        }
        data.setDirty();
        return true;
    }

    public static void configureGun(Entity te, String gunId) {
        ensureReflection();
        Item gunItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("tacz:modern_kinetic_gun"));
        if (gunItem == Items.AIR) return;
        ItemStack st = new ItemStack(gunItem, 1);
        CompoundTag tag = new CompoundTag();
        tag.putString("GunId", gunId);
        tag.putInt("GunCurrentAmmoCount", 30);
        tag.putString("GunFireMode", "AUTO");
        tag.putBoolean("HasBulletInBarrel", true);
        st.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        invokeVoid(M_SET_GUN_STACK, te, st);
    }

    private static void assignAllyTeam(ServerLevel ow, Entity ent) {
        Scoreboard sb = ow.getScoreboard();
        PlayerTeam team = sb.getPlayerTeam("starfall_allies");
        if (team == null) {
            team = sb.addPlayerTeam("starfall_allies");
            team.setAllowFriendlyFire(false);
        }
        String name = ent.getScoreboardName();
        if (sb.getPlayersTeam(name) != team) {
            sb.addPlayerToTeam(name, team);
        }
    }

    private static Entity findEntity(ServerLevel ow, DefenseStore.TaczTurretRecord rec) {
        if (rec.entityUuid != null && !rec.entityUuid.isBlank()) {
            try {
                Entity found = ow.getEntity(UUID.fromString(rec.entityUuid));
                if (found != null && found.isAlive()) return found;
            } catch (IllegalArgumentException ignored) {
            }
        }
        return null;
    }

    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel ow) || ow != ow.getServer().overworld()) return;
        Entity e = event.getEntity();
        if (!isTurretEntity(e) || e.getTags().contains("starfall_enemy_turret")) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        DefenseStore store = data.getDefenseStore();
        String uuidStr = e.getUUID().toString();
        if (store.consumePendingDiscardTaczUuid(uuidStr)) {
            e.discard();
            event.setCanceled(true);
            data.setDirty();
            return;
        }
        ensureReflection();
        invokeVoid(M_SET_PLAYER_TARGETING, e, PlayerTargeting.NEVER);
        assignAllyTeam(ow, e);
        if (e.getTags().contains("starfall_tacz_deploying")) {
            return;
        }
        if (store.findTaczTurretByEntityUuid(uuidStr) == null) {
            if (data.getPendingDawnRestoreDay() > 0) return;
            String zone = resolveZoneForPos(data, e.getX(), e.getZ());
            if (zone != null) {
                DefenseConfig cfg = com.starfall.bastion.config.StarfallConfig.get().defense();
                int maxCap;
                if ("hq".equalsIgnoreCase(zone)) {
                    maxCap = cfg.taczMaxHqCount(Math.max(0, store.getPower().reactorTier));
                } else {
                    LogisticsStore.OutpostLogisticsState op = data.getLogisticsStore().getOutpost(zone);
                    StructureRegistry.StructureEntry opEntry = data.getStructureRegistry().get(zone);
                    int opTier = op != null ? op.tier : (opEntry != null ? Math.max(1, opEntry.tier()) : 1);
                    maxCap = cfg.taczMaxPerOutpost(Math.max(1, opTier));
                }
                int existingInZone = 0;
                for (DefenseStore.TaczTurretRecord r : store.allTaczTurrets()) {
                    if (zone.equalsIgnoreCase(r.ownerZone)) existingInZone++;
                }
                if (existingInZone >= maxCap) {
                    invokeVoid(M_SET_ENABLE_TYPE, e, TurretEnableType.ALWAYS_OFF);
                    invokeVoid(M_SET_INFINITE_AMMO, e, false);
                    return;
                }
                DefenseStore.TaczTurretRecord rec = new DefenseStore.TaczTurretRecord(store.allocateTaczTurretId());
                rec.entityUuid = uuidStr;
                rec.ownerZone = zone;
                rec.gunId = cfg.taczDefaultGunId();
                rec.x = e.getX();
                rec.y = e.getY();
                rec.z = e.getZ();
                rec.active = true;
                rec.starvedReserveShotsRemaining = cfg.taczStarvedReserveShots();
                rec.createdDay = Math.max(1, data.getDayNumber());
                store.putTaczTurret(rec);
                e.setInvulnerable(true);
                if (e instanceof Mob m) m.setPersistenceRequired();
                e.addTag("starfall_tacz_turret");
                e.addTag("starfall_friendly_defender");
                data.setDirty();
            }
        }
    }

    private static String resolveZoneForPos(CampaignSavedData data, double x, double z) {
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs != null && x >= hqs.minX() && x <= hqs.maxX() && z >= hqs.minZ() && z <= hqs.maxZ()) {
            return "hq";
        }
        for (StructureRegistry.StructureEntry e : reg.listByKind(StructureRegistry.StructureKind.OUTPOST_FRIENDLY)) {
            if (x >= e.minX() - 8 && x <= e.maxX() + 8 && z >= e.minZ() - 8 && z <= e.maxZ() + 8) {
                return e.id();
            }
        }
        return null;
    }

    /** Synchronizes TurretAllies, ammo regime, power state, and zero-FF targeting for all managed turrets. */
    public static int tickAll(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, DefenseConfig cfg, boolean taczPowered) {
        ensureReflection();
        DefenseStore store = data.getDefenseStore();
        TurretAllies allies = null;
        try {
            allies = TurretAllies.get(srv);
        } catch (Throwable ignored) {
        }
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();
        DefenseStore.TurretFireMode mode = store.getTurretFireMode();
        double range = cfg.taczRange();
        int activeCount = 0;

        for (DefenseStore.TaczTurretRecord rec : store.allTaczTurrets()) {
            boolean isHq = rec.ownerZone == null || rec.ownerZone.isBlank() || "hq".equalsIgnoreCase(rec.ownerZone);
            boolean starved = false;
            boolean zonePowered = taczPowered;
            if (!isHq) {
                LogisticsStore.OutpostLogisticsState op = data.getLogisticsStore().getOutpost(rec.ownerZone);
                boolean disabled = data.getWarfrontStore().isOutpostDisabled(rec.ownerZone);
                var wfOp = data.getWarfrontStore().getOutpost(rec.ownerZone);
                boolean enemyOwned = (op != null && !op.friendly)
                        || (wfOp != null && wfOp.owner == com.starfall.bastion.warfront.WarfrontStore.Faction.ENEMY);
                if (disabled || enemyOwned) {
                    zonePowered = false; // immediately power down disabled / lost outpost turrets (zero reserve shots)
                }
                starved = op != null && op.isStarved();
            }

            Entity raw = findEntity(ow, rec);
            if (raw == null && rec.needsRespawn && ow.areEntitiesLoaded(ChunkPos.asLong(BlockPos.containing(rec.x, rec.y, rec.z)))) {
                if (respawnMissingTurret(ow, store, rec, cfg)) {
                    data.setDirty();
                    raw = findEntity(ow, rec);
                }
            }
            if (!(raw instanceof Mob mob) || !isTurretEntity(raw)) {
                continue;
            }
            if (rec.needsRespawn) {
                rec.needsRespawn = false;
                data.setDirty();
            }
            boolean wasStarvedBefore = rec.lastStarvedState;
            int prevRes = rec.starvedReserveShotsRemaining;
            double px = rec.x, py = rec.y, pz = rec.z;
            DefenseTargetingLogic.TaczAmmoStatus status = DefenseTargetingLogic.evaluateTaczAmmo(
                    rec, zonePowered, starved, cfg.taczStarvedReserveShots()
            );
            boolean justEnteredStarved = !wasStarvedBefore && status == DefenseTargetingLogic.TaczAmmoStatus.STARVED_RESERVE_FIRING;
            boolean justResupplied = wasStarvedBefore && status == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED;
            boolean canFire = (status == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_HQ
                    || status == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED
                    || status == DefenseTargetingLogic.TaczAmmoStatus.STARVED_RESERVE_FIRING);
            rec.x = mob.getX();
            rec.y = mob.getY();
            rec.z = mob.getZ();
            if (rec.lastStarvedState != wasStarvedBefore || rec.starvedReserveShotsRemaining != prevRes
                    || Math.abs(rec.x - px) > 0.25 || Math.abs(rec.y - py) > 0.25 || Math.abs(rec.z - pz) > 0.25) {
                data.setDirty();
            }

            invokeVoid(M_SET_PLAYER_TARGETING, mob, PlayerTargeting.NEVER);
            UUID ownerUuid = getOwnerUuid(mob);
            if (allies != null && ownerUuid != null) {
                for (ServerPlayer sp : players) {
                    if (sp != null && !sp.getUUID().equals(ownerUuid) && !allies.isAlly(ownerUuid, sp.getUUID())) {
                        allies.addAlly(ownerUuid, sp.getUUID());
                    }
                }
            }

            if (mob.getTarget() != null && (MffsAllyFilter.isFriendlyPassThrough(mob.getTarget()) || !mob.getTarget().isAlive())) {
                mob.setTarget(null);
            }

            TurretEnergyStorage tes = getEnergyStorage(mob);
            if (canFire) {
                activeCount++;
                invokeVoid(M_SET_ENABLE_TYPE, mob, TurretEnableType.ALWAYS_ON);
                invokeVoid(M_SET_INFINITE_AMMO, mob,
                        status == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_HQ
                                || status == DefenseTargetingLogic.TaczAmmoStatus.INFINITE_OUTPOST_SUPPLIED);
                if (tes != null && tes.getEnergyStored() < tes.getMaxEnergyStored()) {
                    tes.setEnergy(tes.getMaxEnergyStored());
                }

                if (status == DefenseTargetingLogic.TaczAmmoStatus.STARVED_RESERVE_FIRING) {
                    syncStarvedGunAmmoCount(mob, rec, justEnteredStarved);
                } else if (justResupplied) {
                    syncStarvedGunAmmoCount(mob, rec, true);
                }

                if (LAST_SHOT_FIELD != null) {
                    try {
                        int shotTick = LAST_SHOT_FIELD.getInt(mob);
                        Integer prev = LAST_SHOT_TRACKER.put(mob.getUUID(), shotTick);
                        if (prev != null && shotTick > prev) {
                            if (status == DefenseTargetingLogic.TaczAmmoStatus.STARVED_RESERVE_FIRING) {
                                // Read actual remaining magazine ammo when starved so bursts cannot undercount
                                int liveMag = readGunAmmoCount(mob);
                                if (liveMag >= 0 && liveMag < rec.starvedReserveShotsRemaining) {
                                    rec.shotsFired += (rec.starvedReserveShotsRemaining - liveMag);
                                    rec.starvedReserveShotsRemaining = liveMag;
                                } else {
                                    DefenseTargetingLogic.consumeTaczShot(rec, status);
                                }
                            } else {
                                DefenseTargetingLogic.consumeTaczShot(rec, status);
                            }
                            data.setDirty();
                        }
                    } catch (Throwable ignored) {
                    }
                }

                double minYScan = Math.max(ow.getMinBuildHeight(), mob.getY() - range);
                double maxYScan = Math.min(ow.getMaxBuildHeight(), mob.getY() + range);
                AABB scan = new AABB(mob.getX() - range, minYScan, mob.getZ() - range, mob.getX() + range, maxYScan, mob.getZ() + range);
                List<LivingEntity> candsEnt = ow.getEntitiesOfClass(LivingEntity.class, scan, LivingEntity::isAlive);
                List<DefenseTargetingLogic.TargetCandidate> cands = new ArrayList<>();
                Map<String, LivingEntity> byId = new HashMap<>();
                for (LivingEntity le : candsEnt) {
                    if (MffsAllyFilter.isFriendlyPassThrough(le)) continue;
                    if (!MffsAllyFilter.isExplicitEnemy(le)) continue;
                    String id = le.getUUID().toString();
                    boolean airborne = (le.getY() - mob.getY()) >= 4.0 || le.getTags().contains("starfall_air_unit");
                    cands.add(new DefenseTargetingLogic.TargetCandidate(
                            id, le.getX(), le.getY() + le.getBbHeight() * 0.5, le.getZ(),
                            le.getHealth(), true, false, airborne, mob.distanceToSqr(le)
                    ));
                    byId.put(id, le);
                }
                DefenseTargetingLogic.TargetCandidate pick = DefenseTargetingLogic.selectBestTarget(
                        cands, mode, false, mob.getY(), 4.0, range
                );
                if (pick != null) {
                    LivingEntity tgt = byId.get(pick.id());
                    if (tgt != null && !MffsAllyFilter.isFriendlyPassThrough(tgt)) {
                        mob.setTarget(tgt);
                    }
                }
            } else {
                mob.setTarget(null);
                invokeVoid(M_SET_INFINITE_AMMO, mob, false);
                invokeVoid(M_SET_ENABLE_TYPE, mob, TurretEnableType.ALWAYS_OFF);
                if (tes != null && tes.getEnergyStored() > 0) {
                    tes.setEnergy(0);
                }
            }
        }
        return activeCount;
    }

    /** Explicit helper for automated probes & tests verifying outpost starved countdown behavior. */
    public static boolean fireSimulatedShot(CampaignSavedData data, DefenseConfig cfg, String turretId, boolean taczPowered) {
        DefenseStore.TaczTurretRecord rec = data.getDefenseStore().getTaczTurret(turretId);
        if (rec == null) return false;
        boolean isHq = rec.ownerZone == null || rec.ownerZone.isBlank() || "hq".equalsIgnoreCase(rec.ownerZone);
        boolean starved = false;
        if (!isHq) {
            LogisticsStore.OutpostLogisticsState op = data.getLogisticsStore().getOutpost(rec.ownerZone);
            starved = op != null && op.isStarved();
        }
        DefenseTargetingLogic.TaczAmmoStatus status = DefenseTargetingLogic.evaluateTaczAmmo(
                rec, taczPowered, starved, cfg.taczStarvedReserveShots()
        );
        boolean fired = DefenseTargetingLogic.consumeTaczShot(rec, status);
        if (fired) data.setDirty();
        return fired;
    }

    private static int readGunAmmoCount(Entity te) {
        try {
            ItemStack st = (ItemStack) te.getClass().getMethod("getGunStack").invoke(te);
            if (st == null || st.isEmpty()) return -1;
            CustomData cd = st.get(DataComponents.CUSTOM_DATA);
            if (cd == null) return -1;
            CompoundTag tag = cd.copyTag();
            return tag.contains("GunCurrentAmmoCount") ? Math.max(0, tag.getInt("GunCurrentAmmoCount")) : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void syncStarvedGunAmmoCount(Entity te, DefenseStore.TaczTurretRecord rec, boolean allowRefill) {
        try {
            ItemStack st = (ItemStack) te.getClass().getMethod("getGunStack").invoke(te);
            if (st == null || st.isEmpty()) return;
            CustomData cd = st.get(DataComponents.CUSTOM_DATA);
            if (cd == null) return;
            CompoundTag tag = cd.copyTag();
            int cur = tag.contains("GunCurrentAmmoCount") ? tag.getInt("GunCurrentAmmoCount") : rec.starvedReserveShotsRemaining;
            int target = Math.max(0, rec.starvedReserveShotsRemaining);
            if (cur > target || (allowRefill && cur < target)) {
                CustomData.update(DataComponents.CUSTOM_DATA, st, t -> {
                    t.putInt("GunCurrentAmmoCount", target);
                    if (target > 0) t.putBoolean("HasBulletInBarrel", true);
                });
                invokeVoid(M_SET_GUN_STACK, te, st);
            }
        } catch (Throwable ignored) {
        }
    }

    public static void discardPostDawnTurrets(ServerLevel ow, DefenseStore current, DefenseStore dawn) {
        ensureReflection();
        java.util.Set<String> dawnAliveUuids = new java.util.HashSet<>();
        if (dawn != null) {
            for (DefenseStore.TaczTurretRecord dr : dawn.allTaczTurrets()) {
                if (dr.entityUuid != null && !dr.entityUuid.isBlank()) {
                    dawnAliveUuids.add(dr.entityUuid);
                }
            }
        }
        for (DefenseStore.TaczTurretRecord r : current.allTaczTurrets()) {
            DefenseStore.TaczTurretRecord dawnRec = dawn == null ? null : dawn.getTaczTurret(r.turretId);
            boolean uuidReplaced = dawnRec != null
                    && r.entityUuid != null && !r.entityUuid.isBlank()
                    && !r.entityUuid.equals(dawnRec.entityUuid)
                    && !dawnAliveUuids.contains(r.entityUuid);
            if (dawnRec == null || uuidReplaced) {
                if (r.entityUuid != null && !r.entityUuid.isBlank()) {
                    try {
                        LAST_SHOT_TRACKER.remove(UUID.fromString(r.entityUuid));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                Entity e = findEntity(ow, r);
                if (e != null) {
                    if (isTurretEntity(e)) invokeVoid(M_SET_GUN_STACK, e, ItemStack.EMPTY);
                    e.discard();
                } else if (r.entityUuid != null && !r.entityUuid.isBlank()) {
                    dawnQueueDiscard(dawn, current, r.entityUuid);
                }
            }
        }
    }

    private static void dawnQueueDiscard(DefenseStore dawn, DefenseStore current, String uuid) {
        if (dawn != null) {
            dawn.addPendingDiscardTaczUuid(uuid);
        } else {
            current.addPendingDiscardTaczUuid(uuid);
        }
    }

    // --- Anti-Tamper & Zero-Drop Protections ---

    public static void onAttackEntity(AttackEntityEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isManagedTurret(event.getTarget())) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[砲塔保護] §f請使用 /starfall defense turret reclaim <id> 安全回收。"), true);
        }
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isManagedTurret(event.getTarget())) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            sp.displayClientMessage(Component.literal("§c[砲塔保護] §fPhase 4 砲塔採統一指令控制（GUI 留待 Phase 10）。"), true);
        }
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isManagedTurret(event.getTarget())) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
        }
    }

    public static void onLivingDrops(LivingDropsEvent event) {
        if (isManagedTurret(event.getEntity())) {
            event.getDrops().clear();
            event.setCanceled(true);
        }
    }
}
