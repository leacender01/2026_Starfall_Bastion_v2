package com.starfall.bastion.warfront;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.BaseMerchantService;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.companion.CompanionConfig;
import com.starfall.bastion.companion.CompanionTacticsLogic;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.defense.MffsAllyFilter;
import com.starfall.bastion.defense.PowerGridLogic;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Phase 6 Large-Scale Java Squad AI Service:
 * - Track 1: Barracks automated 3-wave rotating friendly squads (max 16)
 * - Track 2: Airpad-charged armored spearhead release (max 2 vehicles + escort)
 * - Enemy tactical squads (rifleman/heavy/marksman/at/breacher/mortar) + vehicles/gunships/boats
 * - Off-screen virtualization (>152m demat / <128m mat), strict sliced stride (<3ms/tick budget)
 * - Squad focus-fire, flanking offset, cover-trading, gate transit, and Night Frontline Surge
 */
public final class WarfrontSquadAiService {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallWarfrontAI");
    public static final String TAG_WF_UNIT = "starfall_warfront_unit";
    public static final String TAG_WF_FRIENDLY = "starfall_warfront_friendly";
    public static final String TAG_WF_ENEMY = "starfall_warfront_enemy";
    public static final String TAG_WF_SPAWNING = "starfall_warfront_spawning";
    public static final String TAG_WF_ID_PREFIX = "starfall_warfront_id_";
    public static final String TAG_WF_SQUAD_PREFIX = "starfall_warfront_squad_";
    public static final String TAG_WF_VEHICLE = "starfall_warfront_vehicle";
    public static final String TAG_WF_DRIVER = "starfall_warfront_driver";
    public static final String TAG_HOSTILE = "starfall_hostile";
    public static final String TAG_ENEMY = "starfall_enemy";
    public static final String TAG_ENEMY_VEHICLE = "starfall_enemy_vehicle";

    private static final Map<String, String> SQUAD_FOCUS_TARGET = new HashMap<>();
    private static final Map<String, Integer> SQUAD_FOCUS_TICK = new HashMap<>();
    private static final Map<String, Integer> UNIT_LAST_MAT_TICK = new HashMap<>();
    private static int waveCheckAccum = 0;

    private WarfrontSquadAiService() {}

    public static void resetRuntime() {
        SQUAD_FOCUS_TARGET.clear();
        SQUAD_FOCUS_TICK.clear();
        UNIT_LAST_MAT_TICK.clear();
        waveCheckAccum = 0;
    }

    public static boolean isWarfrontEntity(Entity e) {
        return e != null && e.getTags().contains(TAG_WF_UNIT);
    }

    public static String extractUnitId(Entity e) {
        if (e == null) return null;
        for (String t : e.getTags()) {
            if (t.startsWith(TAG_WF_ID_PREFIX)) return t.substring(TAG_WF_ID_PREFIX.length());
        }
        return null;
    }

    public static void assignEnemyTeam(ServerLevel ow, Entity ent) {
        Scoreboard sb = ow.getScoreboard();
        PlayerTeam team = sb.getPlayerTeam("starfall_enemies");
        if (team == null) {
            team = sb.addPlayerTeam("starfall_enemies");
        }
        team.setAllowFriendlyFire(false);
        String name = ent.getScoreboardName();
        if (sb.getPlayersTeam(name) != team) {
            sb.addPlayerToTeam(name, team);
        }
    }

    public static double resolveGroundY(ServerLevel ow, int x, int z, int fallbackY) {
        BlockPos p = new BlockPos(x, fallbackY, z);
        if (ow.isLoaded(p)) {
            int h = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            if (h >= 48) return h;
        }
        return fallbackY;
    }

    // --- Spawning ---

    public static int spawnFriendlySquad(
            ServerLevel ow, CampaignSavedData data, List<String> roles,
            double ox, double oy, double oz, String targetOutpostId, boolean isSpearhead
    ) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        CompanionConfig compCfg = StarfallConfig.get().companions();
        String squadId = ws.allocateSquadId("fsq");
        int cap = cfg.maxActiveFriendlySquadUnits();
        int spawned = 0;
        int day = Math.max(1, data.getDayNumber());

        for (int i = 0; i < roles.size(); i++) {
            if (ws.countAliveFriendlySquadInfantry() >= cap) break;
            String roleId = roles.get(i);
            CompanionConfig.RoleDef rDef = compCfg.role(roleId);
            if (rDef == null) rDef = compCfg.role("rifleman");
            if (rDef == null) continue;

            double fx = ox + ((i % 2) - 0.5) * 2.5;
            double fz = oz + ((i / 2) - 0.5) * 2.5;
            double fy = resolveGroundY(ow, (int) Math.floor(fx), (int) Math.floor(fz), (int) Math.floor(oy));

            WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId("fu"));
            u.faction = WarfrontStore.Faction.FRIENDLY;
            u.squadId = squadId;
            u.roleId = rDef.roleId();
            u.entityType = "easy_npc:humanoid";
            u.x = fx; u.y = fy; u.z = fz;
            u.maxHp = (float) rDef.maxHp();
            u.hp = u.maxHp;
            u.ammoInMag = rDef.magSize();
            u.targetOutpostId = targetOutpostId == null ? "" : targetOutpostId;
            u.isSpearhead = isSpearhead;
            u.alive = true;
            u.createdDay = day;

            Entity ent = materializeInfantry(ow, data, u, rDef.label(), rDef.maxHp(), rDef.armor(), rDef.moveSpeed(), rDef.gunId(), true);
            u.virtualized = (ent == null);
            ws.putUnit(u);
            spawned++;
        }
        if (spawned > 0) data.setDirty();
        return spawned;
    }

    public static String spawnFriendlySpearheadVehicle(
            ServerLevel ow, CampaignSavedData data, String vehicleEntityId,
            double x, double y, double z, String targetOutpostId
    ) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        if (ws.countAliveUnits(WarfrontStore.Faction.FRIENDLY, true) >= cfg.maxActiveFriendlySpearheadVehicles()) {
            return null;
        }
        WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId("fv"));
        u.faction = WarfrontStore.Faction.FRIENDLY;
        u.squadId = ws.allocateSquadId("sp");
        u.roleId = "spearhead_vehicle";
        u.entityType = vehicleEntityId;
        u.x = x; u.y = y; u.z = z;
        u.maxHp = 220.0f; u.hp = 220.0f;
        u.targetOutpostId = targetOutpostId == null ? "" : targetOutpostId;
        u.isVehicle = true;
        u.isSpearhead = true;
        u.alive = true;
        u.createdDay = Math.max(1, data.getDayNumber());

        Entity veh = materializeVehicle(ow, u, true);
        u.virtualized = (veh == null);
        ws.putUnit(u);
        data.setDirty();
        return u.id;
    }

    public static int spawnEnemySquad(
            ServerLevel ow, CampaignSavedData data, List<String> roles,
            double ox, double oy, double oz, String targetOutpostId, String laneKey,
            boolean isBloodMoon, boolean isContractTarget
    ) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        var diffPreset = StarfallConfig.get().core().difficulties().get(data.getDifficulty().id());
        double hpMult = diffPreset != null ? diffPreset.mobHpMult() : 1.0;
        String squadId = ws.allocateSquadId("esq");
        int cap = cfg.maxActiveEnemyUnits();
        int spawned = 0;
        int day = Math.max(1, data.getDayNumber());

        for (int i = 0; i < roles.size(); i++) {
            if (!isContractTarget && ws.countAliveEnemyRegularUnits() >= cap) break;
            String roleId = roles.get(i);
            WarfrontConfig.EnemyRoleDef rDef = cfg.enemyRole(roleId);
            if (rDef == null) continue;

            double ex = ox + ((i % 2) - 0.5) * 3.0;
            double ez = oz + ((i / 2) - 0.5) * 3.0;
            double ey = resolveGroundY(ow, (int) Math.floor(ex), (int) Math.floor(ez), (int) Math.floor(oy));
            double maxHp = rDef.maxHp() * hpMult * (isContractTarget && i == 0 ? 1.8 : 1.0);

            WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId("eu"));
            u.faction = WarfrontStore.Faction.ENEMY;
            u.squadId = squadId;
            u.roleId = rDef.roleId();
            u.entityType = "easy_npc:humanoid";
            u.x = ex; u.y = ey; u.z = ez;
            u.maxHp = (float) maxHp;
            u.hp = u.maxHp;
            u.ammoInMag = rDef.magSize();
            u.targetOutpostId = targetOutpostId == null ? "" : targetOutpostId;
            u.laneKey = laneKey == null ? "" : laneKey;
            u.isBloodMoonUnit = isBloodMoon;
            u.isContractTarget = isContractTarget;
            u.isHvtCommander = isContractTarget && i == 0;
            u.alive = true;
            u.createdDay = day;

            String label = u.isHvtCommander ? "§4[HVT 指揮官]" : rDef.label();
            Entity ent = materializeInfantry(ow, data, u, label, maxHp, rDef.armor(), rDef.moveSpeed(), rDef.gunId(), false);
            u.virtualized = (ent == null);
            ws.putUnit(u);
            spawned++;
        }
        if (spawned > 0) data.setDirty();
        return spawned;
    }

    public static String spawnEnemyVehicle(
            ServerLevel ow, CampaignSavedData data, String vehicleEntityId,
            double x, double y, double z, boolean isAirborne, boolean isNaval,
            boolean isBloodMoon, String laneKey
    ) {
        return spawnEnemyVehicle(ow, data, vehicleEntityId, x, y, z, isAirborne, isNaval, isBloodMoon, laneKey, "");
    }

    public static String spawnEnemyVehicle(
            ServerLevel ow, CampaignSavedData data, String vehicleEntityId,
            double x, double y, double z, boolean isAirborne, boolean isNaval,
            boolean isBloodMoon, String laneKey, String targetOutpostId
    ) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        boolean isContract = laneKey != null && laneKey.startsWith("contract_");
        if (!isContract && ws.countAliveUnits(WarfrontStore.Faction.ENEMY, true) >= cfg.maxActiveEnemyVehicles()) {
            return null;
        }
        WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId("ev"));
        u.faction = WarfrontStore.Faction.ENEMY;
        u.squadId = ws.allocateSquadId("evsq");
        u.roleId = isAirborne ? "enemy_gunship" : (isNaval ? "enemy_boat" : "enemy_armor");
        u.entityType = vehicleEntityId;
        u.x = x; u.y = y; u.z = z;
        u.maxHp = isAirborne ? 180.0f : (isNaval ? 100.0f : 200.0f);
        u.hp = u.maxHp;
        u.targetOutpostId = targetOutpostId == null ? "" : targetOutpostId;
        u.isVehicle = true;
        u.isAirborne = isAirborne;
        u.isNaval = isNaval;
        u.isBloodMoonUnit = isBloodMoon;
        u.isContractTarget = isContract;
        u.laneKey = laneKey == null ? "" : laneKey;
        u.alive = true;
        u.createdDay = Math.max(1, data.getDayNumber());

        Entity veh = materializeVehicle(ow, u, false);
        u.virtualized = (veh == null);
        ws.putUnit(u);
        data.setDirty();
        return u.id;
    }

    private static Entity materializeInfantry(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u,
            String label, double maxHp, double armor, double speed, String gunId, boolean friendly
    ) {
        BlockPos bp = BlockPos.containing(u.x, u.y, u.z);
        if (!ow.isLoaded(bp)) return null;
        u.y = resolveGroundY(ow, (int) Math.floor(u.x), (int) Math.floor(u.z), (int) Math.floor(u.y));
        bp = BlockPos.containing(u.x, u.y, u.z);
        EntityType<?> npcType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("easy_npc:humanoid"));
        if (npcType == EntityType.PIG) npcType = EntityType.VILLAGER;
        Entity npc = npcType.create(ow, null, bp, MobSpawnType.EVENT, true, false);
        if (npc == null) return null;

        npc.moveTo(u.x, u.y, u.z, ow.random.nextFloat() * 360.0f, 0.0f);
        npc.addTag(TAG_WF_UNIT);
        npc.addTag(TAG_WF_SPAWNING);
        npc.addTag(TAG_WF_ID_PREFIX + u.id);
        npc.addTag(TAG_WF_SQUAD_PREFIX + u.squadId);
        if (friendly) {
            npc.addTag(TAG_WF_FRIENDLY);
            npc.addTag(CompanionAiService.TAG_FRIENDLY);
            CompanionAiService.assignAllyTeam(ow, npc);
            npc.setCustomName(Component.literal((u.isSpearhead ? "§6[矛頭] " : "§a[兵營] ") + label));
        } else {
            npc.addTag(TAG_WF_ENEMY);
            npc.addTag(TAG_HOSTILE);
            npc.addTag(TAG_ENEMY);
            npc.addTag("starfall_warfront_role_" + u.roleId);
            if (u.isContractTarget) npc.addTag("starfall_contract_target");
            assignEnemyTeam(ow, npc);
            npc.setCustomName(Component.literal((u.isBloodMoonUnit ? "§4[血月] " : "§c[敵軍] ") + label));
        }
        npc.setCustomNameVisible(true);
        if (npc instanceof Mob mob) {
            mob.setPersistenceRequired();
            mob.setCanPickUpLoot(false);
            mob.goalSelector.removeAllGoals(g -> true);
            mob.targetSelector.removeAllGoals(g -> true);
            setAttr(mob.getAttribute(Attributes.MAX_HEALTH), maxHp);
            setAttr(mob.getAttribute(Attributes.ARMOR), armor);
            setAttr(mob.getAttribute(Attributes.MOVEMENT_SPEED), speed);
            setAttr(mob.getAttribute(Attributes.FOLLOW_RANGE), 52.0);
            mob.setHealth(Math.max(1.0f, Math.min((float) maxHp, u.hp)));
            mob.setDropChance(EquipmentSlot.MAINHAND, 0.0f);
            mob.setDropChance(EquipmentSlot.OFFHAND, 0.0f);
            mob.setDropChance(EquipmentSlot.HEAD, 0.0f);
            mob.setDropChance(EquipmentSlot.CHEST, 0.0f);
            mob.setDropChance(EquipmentSlot.LEGS, 0.0f);
            mob.setDropChance(EquipmentSlot.FEET, 0.0f);
            Item gunItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("tacz:modern_kinetic_gun"));
            if (gunItem != Items.AIR && gunId != null && !gunId.isBlank()) {
                ItemStack gs = new ItemStack(gunItem, 1);
                net.minecraft.nbt.CompoundTag tag = new net.minecraft.nbt.CompoundTag();
                tag.putString("GunId", gunId);
                tag.putInt("GunCurrentAmmoCount", Math.max(1, u.ammoInMag));
                boolean isSemi = "marksman".equals(u.roleId) || "at".equals(u.roleId);
                tag.putString("GunFireMode", isSemi ? "SEMI" : "AUTO");
                tag.putBoolean("HasBulletInBarrel", true);
                gs.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA,
                        net.minecraft.world.item.component.CustomData.of(tag));
                mob.setItemSlot(EquipmentSlot.MAINHAND, gs);
            }
        }
        try {
            if (!ow.addFreshEntity(npc)) return null;
        } finally {
            npc.removeTag(TAG_WF_SPAWNING);
        }
        u.entityUuid = npc.getUUID().toString();
        return npc;
    }

    private static Entity materializeVehicle(ServerLevel ow, WarfrontStore.SquadUnitRecord u, boolean friendly) {
        BlockPos bp = BlockPos.containing(u.x, u.y, u.z);
        if (!ow.isLoaded(bp)) return null;
        if (u.isNaval) {
            u.y = Math.max(63.0, resolveGroundY(ow, (int) Math.floor(u.x), (int) Math.floor(u.z), 63));
        } else if (!u.isAirborne) {
            u.y = resolveGroundY(ow, (int) Math.floor(u.x), (int) Math.floor(u.z), (int) Math.floor(u.y)) + 0.5;
        }
        ResourceLocation rl = ResourceLocation.tryParse(u.entityType);
        if (rl == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(rl)) return null;
        EntityType<?> et = BuiltInRegistries.ENTITY_TYPE.get(rl);
        Entity veh = et.create(ow);
        if (veh == null) return null;

        veh.moveTo(u.x, u.y, u.z, ow.random.nextFloat() * 360.0f, 0.0f);
        veh.addTag(TAG_WF_UNIT);
        veh.addTag(TAG_WF_SPAWNING);
        veh.addTag(TAG_WF_VEHICLE);
        veh.addTag(TAG_WF_ID_PREFIX + u.id);
        veh.addTag(TAG_WF_SQUAD_PREFIX + u.squadId);
        if (friendly) {
            veh.addTag(TAG_WF_FRIENDLY);
            veh.addTag("starfall_friendly_vehicle");
            CompanionAiService.assignAllyTeam(ow, veh);
        } else {
            veh.addTag(TAG_WF_ENEMY);
            veh.addTag(TAG_HOSTILE);
            veh.addTag(TAG_ENEMY_VEHICLE);
            if (u.isContractTarget) veh.addTag("starfall_contract_target");
            assignEnemyTeam(ow, veh);
        }
        if (veh instanceof VehicleEntity ve) {
            ve.setHealth(Math.max(1.0f, Math.min(ve.getMaxHealth(), u.hp)));
        }
        try {
            if (!ow.addFreshEntity(veh)) return null;
        } finally {
            veh.removeTag(TAG_WF_SPAWNING);
        }
        u.entityUuid = veh.getUUID().toString();
        return veh;
    }

    public static void discardUnitEntity(ServerLevel ow, WarfrontStore ws, WarfrontStore.SquadUnitRecord u) {
        if (u == null) return;
        UNIT_LAST_MAT_TICK.remove(u.id);
        if (u.entityUuid != null && !u.entityUuid.isBlank()) {
            Entity e = findEntity(ow, u.entityUuid);
            if (e != null) {
                e.discard();
            } else if (ws != null) {
                ws.addPendingDiscardUuid(u.entityUuid);
            }
            u.entityUuid = "";
        }
        u.virtualized = true;
    }

    public static Entity findEntity(ServerLevel ow, String uuidStr) {
        if (uuidStr == null || uuidStr.isBlank()) return null;
        try {
            Entity e = ow.getEntity(UUID.fromString(uuidStr));
            if (e != null && e.isAlive()) return e;
        } catch (IllegalArgumentException ignored) {
        }
        return null;
    }

    // --- Main Sliced Tick (< 3ms/tick budget) ---

    public static void tick(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int tickCounter, boolean paused) {
        if (paused) return;
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry reg = data.getStructureRegistry();
        boolean gridOnline = PowerGridLogic.isGridOnline(data.getDefenseStore().getPower());
        boolean barracksDisabled = ws.isStructureDisabled("barracks_quarters");

        // 1. Periodic barracks Track 1 waves, Track 2 spearhead charging, and Night Frontline Surge (every 20 ticks = 1s)
        waveCheckAccum++;
        if (waveCheckAccum >= 20) {
            waveCheckAccum = 0;
            StructureRegistry.StructureEntry airpad = reg.findBySlot("airpad_radar");
            int airpadTier = airpad != null ? airpad.tier() : 0;
            boolean chargedNow = WarfrontDirectorLogic.stepSpearheadCharge(ws, gridOnline, airpadTier, 20, cfg);
            if (chargedNow) {
                srv.getPlayerList().broadcastSystemMessage(Component.literal(
                        "§6§l[裝甲矛頭就緒！] §f載具機庫已完成充能，使用 §e/starfall squad spearhead [outpostId]§f 隨時釋放步坦矛頭波！"
                ), false);
                data.setDirty();
            }
            stepFriendlyBarracksAutoWave(srv, ow, data, cfg, gridOnline && !barracksDisabled);
            stepNightFrontlineSurge(srv, ow, data, cfg);
        }

        // 2. Sliced AI update across all alive warfront units
        List<WarfrontStore.SquadUnitRecord> list = ws.allUnitsSnapshot();
        if (list.isEmpty()) return;

        int stride = Math.max(1, cfg.aiTickSliceStride());
        double matR2 = cfg.materializeRadius() * cfg.materializeRadius();
        double dematR2 = cfg.dematerializeRadius() * cfg.dematerializeRadius();
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();

        for (int idx = 0; idx < list.size(); idx++) {
            WarfrontStore.SquadUnitRecord u = list.get(idx);
            if (!u.alive) continue;
            if (u.fireCooldown > 0) u.fireCooldown--;
            if (u.auxCooldown > 0) u.auxCooldown--;
            if (u.reloadTicks > 0) {
                u.reloadTicks--;
                if (u.reloadTicks == 0) {
                    if (u.faction == WarfrontStore.Faction.FRIENDLY) {
                        CompanionConfig.RoleDef cr = StarfallConfig.get().companions().role(u.roleId);
                        u.ammoInMag = cr != null ? cr.magSize() : 30;
                    } else {
                        u.ammoInMag = cfg.enemyRole(u.roleId).magSize();
                    }
                }
            }
            if ((idx % stride) != (tickCounter % stride)) continue;

            // Compute distance to nearest player for virtualization gating
            double minPlayerD2 = Double.MAX_VALUE;
            for (ServerPlayer sp : players) {
                if (!sp.isAlive() || sp.level() != ow) continue;
                double d2 = (sp.getX() - u.x) * (sp.getX() - u.x) + (sp.getZ() - u.z) * (sp.getZ() - u.z);
                if (d2 < minPlayerD2) minPlayerD2 = d2;
            }
            // Keep contract targets materialized if player is absent in automated probes only when loaded
            boolean keepLoaded = u.isContractTarget || u.isBloodMoonUnit || minPlayerD2 <= matR2;
            if (!u.virtualized && minPlayerD2 > dematR2 && !u.isContractTarget && !u.isBloodMoonUnit) {
                discardUnitEntity(ow, ws, u);
                continue;
            }

            Entity ent = findEntity(ow, u.entityUuid);
            if (ent == null && keepLoaded) {
                int lastMat = UNIT_LAST_MAT_TICK.getOrDefault(u.id, -999);
                if (tickCounter - lastMat >= 20 || tickCounter < lastMat) {
                    UNIT_LAST_MAT_TICK.put(u.id, tickCounter);
                    if (ow.isLoaded(BlockPos.containing(u.x, u.y, u.z))) {
                        if (u.isVehicle) {
                            ent = materializeVehicle(ow, u, u.faction == WarfrontStore.Faction.FRIENDLY);
                        } else if (u.faction == WarfrontStore.Faction.FRIENDLY) {
                            CompanionConfig.RoleDef r = StarfallConfig.get().companions().role(u.roleId);
                            if (r != null) ent = materializeInfantry(ow, data, u, r.label(), r.maxHp(), r.armor(), r.moveSpeed(), r.gunId(), true);
                        } else {
                            WarfrontConfig.EnemyRoleDef er = cfg.enemyRole(u.roleId);
                            if (er != null) ent = materializeInfantry(ow, data, u, u.isHvtCommander ? "§4[HVT 指揮官]" : er.label(), u.maxHp, er.armor(), er.moveSpeed(), er.gunId(), false);
                        }
                        u.virtualized = (ent == null);
                    }
                }
            }

            if (ent == null) {
                stepVirtualMovement(data, u, stride);
                continue;
            }

            u.virtualized = false;
            u.x = ent.getX();
            u.y = ent.getY();
            u.z = ent.getZ();
            if (ent instanceof LivingEntity le) u.hp = le.getHealth();
            else if (ent instanceof VehicleEntity ve) {
                if (ve.isWreck()) {
                    WarfrontManager.handleWarfrontVehicleDestroyed(ve);
                    continue;
                }
                u.hp = ve.getHealth();
            }

            if (u.isVehicle) {
                stepVehicleUnit(ow, data, ent, u, cfg, tickCounter, stride);
            } else if (ent instanceof Mob mob) {
                stepInfantryUnit(ow, data, mob, u, cfg, tickCounter, stride);
            }
        }
    }

    private static void stepFriendlyBarracksAutoWave(
            MinecraftServer srv, ServerLevel ow, CampaignSavedData data, WarfrontConfig cfg, boolean canSpawn
    ) {
        WarfrontStore ws = data.getWarfrontStore();
        if (!canSpawn) return;
        int cd = ws.getFriendlyWaveCooldownTicks();
        if (cd > 0) {
            ws.setFriendlyWaveCooldownTicks(Math.max(0, cd - 20));
            return;
        }
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry barracks = reg.findBySlot("barracks_quarters");
        int bTier = barracks != null ? barracks.tier() : 0;
        int maxInfantry = Math.min(cfg.maxActiveFriendlySquadUnits(), cfg.friendlySquadCap(bTier) * 4);
        int missing = maxInfantry - ws.countAliveFriendlySquadInfantry();
        if (missing <= 0) {
            ws.setFriendlyWaveCooldownTicks(200);
            return;
        }
        StructureRegistry.StructureEntry arms = reg.findBySlot("arms_logistics");
        StructureRegistry.StructureEntry hosp = reg.findBySlot("field_hospital");
        List<String> fullRoles = WarfrontDirectorLogic.selectRotatingWaveRoles(
                ws.getFriendlyWaveCycleIndex(),
                arms != null ? arms.tier() : 0,
                hosp != null ? hosp.tier() : 0
        );
        List<String> roles = missing >= fullRoles.size() ? fullRoles : fullRoles.subList(0, missing);
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return;
        double sx = barracks != null ? (barracks.minX() + barracks.maxX()) * 0.5 : hq.x();
        double sy = barracks != null ? barracks.originY() + 1.0 : hq.y() + 1.0;
        double sz = barracks != null ? (barracks.minZ() + barracks.maxZ()) * 0.5 : hq.z();
        String target = resolveFriendlyOrderTargetId(data, ws);
        int n = spawnFriendlySquad(ow, data, roles, sx, sy, sz, target, false);
        if (n > 0) {
            ws.setFriendlyWaveCycleIndex(ws.getFriendlyWaveCycleIndex() + 1);
            ws.setFriendlyWaveCooldownTicks(cfg.friendlyWaveIntervalSeconds() * 20);
            data.setDirty();
        }
    }

    private static void stepNightFrontlineSurge(
            MinecraftServer srv, ServerLevel ow, CampaignSavedData data, WarfrontConfig cfg
    ) {
        long tod = Math.floorMod(ow.getDayTime(), 24000L);
        boolean isNight = tod >= 12500L && tod < 23500L;
        if (!isNight) return;

        WarfrontStore ws = data.getWarfrontStore();
        int cd = ws.getNightSurgeCooldownTicks();
        if (cd > 0) {
            ws.setNightSurgeCooldownTicks(Math.max(0, cd - 20));
            return;
        }
        if (ws.countAliveEnemyRegularUnits() >= cfg.maxActiveEnemyUnits() - 4) {
            ws.setNightSurgeCooldownTicks(160);
            return;
        }
        // Deep Warfront Night Surge: spawn strictly at border ENEMY outpost adjacent to highest-heat targetFriendly!
        WarfrontDirectorLogic.AdjacencyResult adj = OutpostContestAndContractService.getCachedAdjacency(data);
        String targetFriendly = WarfrontDirectorLogic.pickPriorityCounterattackTarget(adj.borderFriendly(), ws, ow.getGameTime());
        if (targetFriendly == null) {
            // All border friendly outposts are grace-protected; hold regular surge (do NOT bypass straight to HQ!)
            ws.setNightSurgeCooldownTicks(200);
            return;
        }
        String spawnEnemyOp = null;
        for (String nb : adj.neighbors().getOrDefault(targetFriendly, Set.of())) {
            if (adj.borderEnemy().contains(nb)) {
                spawnEnemyOp = nb;
                break;
            }
        }
        if (spawnEnemyOp == null) {
            spawnEnemyOp = adj.borderEnemy().stream().findFirst().orElse(null);
        }
        if (spawnEnemyOp == null) return;

        StructureRegistry.StructureEntry opE = data.getStructureRegistry().get(spawnEnemyOp);
        if (opE == null) return;
        double heat = ws.getOutpost(targetFriendly) != null ? ws.getOutpost(targetFriendly).laneHeat : 0.0;
        int heatLv = WarfrontDirectorLogic.laneHeatLevel(heat, cfg);

        List<String> roles = switch (heatLv) {
            case 3 -> List.of("heavy", "at", "marksman", "breacher", "mortar");
            case 2 -> List.of("rifleman", "heavy", "marksman", "at");
            default -> List.of("rifleman", "rifleman", "heavy", "breacher");
        };
        double sx = (opE.minX() + opE.maxX()) * 0.5;
        double sz = (opE.minZ() + opE.maxZ()) * 0.5;
        double sy = resolveGroundY(ow, (int) Math.floor(sx), (int) Math.floor(sz), opE.originY() + 1);
        spawnEnemySquad(ow, data, roles, sx, sy, sz, targetFriendly, spawnEnemyOp, false, false);

        if (heatLv >= 3 && ow.random.nextDouble() < cfg.nightSurgeArmorBonusChance()) {
            spawnEnemyVehicle(ow, data, "superbwarfare:sodayo_pick_up_hmg", sx + 4, sy + 1, sz + 4, false, false, false, spawnEnemyOp, targetFriendly);
        }
        int nextInterval = (int) Math.round(1200 / Math.max(1.0, cfg.nightSurgeSpawnMult()));
        ws.setNightSurgeCooldownTicks(ws.getWeather().bloodMoonActive ? Math.max(400, nextInterval / 2) : nextInterval);
        data.setDirty();
    }

    private static void stepVirtualMovement(CampaignSavedData data, WarfrontStore.SquadUnitRecord u, int stride) {
        Vec3 goal = resolveObjectivePos(data, u);
        if (goal == null) return;
        double dx = goal.x - u.x;
        double dz = goal.z - u.z;
        double dist = Math.hypot(dx, dz);
        if (dist <= 6.0) return;
        double step = Math.min(dist, (u.isVehicle ? 0.40 : 0.22) * stride);
        u.x += (dx / dist) * step;
        u.z += (dz / dist) * step;
    }

    private static void stepVehicleUnit(
            ServerLevel ow, CampaignSavedData data, Entity ent,
            WarfrontStore.SquadUnitRecord u, WarfrontConfig cfg, int tickCounter, int stride
    ) {
        Vec3 goal = resolveObjectivePos(data, u);
        if (u.isAirborne) {
            SiteAnchor hq = data.getHqAnchor();
            double cx = hq != null ? hq.x() : u.x;
            double cz = hq != null ? hq.z() : u.z;
            double targetAlt = (hq != null ? hq.y() : 64) + 17.0;
            double angle = (ow.getGameTime() * 0.015) + u.id.hashCode() * 0.1;
            double tx = cx + Math.cos(angle) * 42.0;
            double tz = cz + Math.sin(angle) * 42.0;
            double dx = tx - ent.getX();
            double dy = targetAlt - ent.getY();
            double dz = tz - ent.getZ();
            Vec3 next = new Vec3(dx, dy, dz);
            if (next.lengthSqr() > 0.25) next = next.normalize().scale(0.32 * stride);
            ent.setDeltaMovement(next);
            ent.setPos(ent.getX() + next.x, ent.getY() + next.y, ent.getZ() + next.z);
            ent.setYRot((float) (Math.toDegrees(Math.atan2(cz - ent.getZ(), cx - ent.getX())) - 90.0));
        } else if (goal != null) {
            double dx = goal.x - ent.getX();
            double dz = goal.z - ent.getZ();
            double dist = Math.hypot(dx, dz);
            if (dist > 14.0) {
                double spd = (u.isNaval ? 0.30 : 0.22) * stride;
                double vx = (dx / dist) * spd;
                double vz = (dz / dist) * spd;
                ent.setDeltaMovement(vx, ent.getDeltaMovement().y, vz);
                ent.setYRot((float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0));
            } else {
                ent.setDeltaMovement(0.0, ent.getDeltaMovement().y, 0.0);
            }
        }

        // Periodic mounted autocannon / HMG engagement (strict zero friendly fire)
        if (u.fireCooldown <= 0) {
            boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
            double range = u.isAirborne ? 58.0 : 44.0;
            double fogMult = WeatherAndBloodMoonService.getEffectiveDetectRangeMultiplier(ow, data, null);
            double effRange = range * fogMult;
            AABB box = ent.getBoundingBox().inflate(effRange);
            Entity best = null;
            double bestD2 = Double.MAX_VALUE;
            for (Entity cand : ow.getEntities(ent, box, e -> e.isAlive() && (e instanceof LivingEntity || e instanceof VehicleEntity))) {
                if (!isValidOpponent(cand, friendly)) continue;
                if (cand instanceof VehicleEntity ve && ve.isWreck()) continue;
                double d2 = cand.distanceToSqr(ent);
                if (d2 < bestD2 && d2 <= effRange * effRange) {
                    bestD2 = d2;
                    best = cand;
                }
            }
            if (best != null) {
                float dmg = u.isAirborne ? 7.0f : (u.entityType.contains("bmp_2") ? 12.0f : 8.5f);
                best.hurt(ow.damageSources().generic(), dmg);
                Vec3 from = new Vec3(ent.getX(), ent.getY() + ent.getBbHeight() * 0.7, ent.getZ());
                Vec3 to = new Vec3(best.getX(), best.getY() + best.getBbHeight() * 0.5, best.getZ());
                for (int k = 1; k <= 4; k++) {
                    double t = k / 5.0;
                    ow.sendParticles(ParticleTypes.CRIT,
                            from.x + (to.x - from.x) * t,
                            from.y + (to.y - from.y) * t,
                            from.z + (to.z - from.z) * t,
                            1, 0.05, 0.05, 0.05, 0.0);
                }
                ow.playSound(null, ent.blockPosition(), SoundEvents.GENERIC_EXPLODE.value(),
                        friendly ? SoundSource.PLAYERS : SoundSource.HOSTILE, 0.35f, 1.5f);
                u.fireCooldown = u.isAirborne ? 24 : 28;
            } else {
                u.fireCooldown = 16;
            }
        }
    }

    private static void stepInfantryUnit(
            ServerLevel ow, CampaignSavedData data, Mob mob,
            WarfrontStore.SquadUnitRecord u, WarfrontConfig cfg, int tickCounter, int stride
    ) {
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        double fogMult = WeatherAndBloodMoonService.getEffectiveDetectRangeMultiplier(ow, data, mob);
        double engageRange;
        double minPrefRange;
        double moveSpeed;
        String gunId;
        String ammoId;
        float bulletDmg;
        float bulletSpd;
        float spreadDeg;
        int reloadTicks;
        int fireInterval;
        boolean isAt;
        boolean isMarksman;

        if (friendly) {
            CompanionConfig.RoleDef r = StarfallConfig.get().companions().role(u.roleId);
            if (r == null) r = StarfallConfig.get().companions().role("rifleman");
            engageRange = r.engageRange() * fogMult;
            minPrefRange = r.minPreferredRange();
            moveSpeed = r.moveSpeed();
            gunId = r.gunId();
            ammoId = r.ammoId();
            bulletDmg = r.bulletDamage();
            bulletSpd = r.bulletSpeed();
            spreadDeg = r.spreadDeg();
            reloadTicks = r.reloadTicks();
            fireInterval = r.fireIntervalTicks();
            isAt = r.isAntiTank();
            isMarksman = r.isMarksman();
        } else {
            WarfrontConfig.EnemyRoleDef er = cfg.enemyRole(u.roleId);
            engageRange = er.engageRange() * fogMult;
            minPrefRange = er.minPreferredRange();
            moveSpeed = er.moveSpeed();
            gunId = er.gunId();
            ammoId = er.ammoId();
            bulletDmg = er.bulletDamage();
            bulletSpd = er.bulletSpeed();
            spreadDeg = er.spreadDeg();
            reloadTicks = er.reloadTicks();
            fireInterval = er.fireIntervalTicks();
            isAt = "at".equals(er.roleId());
            isMarksman = "marksman".equals(er.roleId());
        }

        // Mortar warning telegraph -> controlled siege blast
        if (!friendly && u.mortarWarningActive) {
            u.mortarWarningTicks -= stride;
            ow.sendParticles(ParticleTypes.FLAME, u.mortarTargetX, u.mortarTargetY + 0.4, u.mortarTargetZ, 3, 0.4, 0.1, 0.4, 0.02);
            if (u.mortarWarningTicks <= 0) {
                u.mortarWarningActive = false;
                WeatherAndBloodMoonService.applyControlledSiegeBlast(
                        ow, data,
                        new Vec3(u.mortarTargetX, u.mortarTargetY, u.mortarTargetZ),
                        cfg.mortarBlastRadius(), cfg.mortarDamage(), true, "敵軍迫擊砲"
                );
            }
        }

        // Enemy Core attack if inside Bastion Core reach (daytime contract targets never rush HQ core!)
        if (!friendly && !u.isContractTarget && data.getHqAnchor() != null && data.getPhase() == CampaignPhase.ACTIVE) {
            SiteAnchor hq = data.getHqAnchor();
            double dCoreSq = mob.distanceToSqr(hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5);
            if (dCoreSq <= 144.0 && u.auxCooldown <= 0) {
                CoreCampaignManager.damageCore(ow.getServer(), "breacher".equals(u.roleId) ? 14 : 5);
                u.auxCooldown = 40;
            }
        }

        // Combat scanning with squad focus-fire cache
        Entity target = findTargetForUnit(ow, mob, u, engageRange, tickCounter);
        if (target != null) {
            mob.getLookControl().setLookAt(target, 30.0f, 30.0f);
            double dist = Math.sqrt(mob.distanceToSqr(target));

            // Retreat to cover if HP critically low (<35%)
            if (u.hp < u.maxHp * 0.35f && !isAt && !"breacher".equals(u.roleId)) {
                double dx = mob.getX() - target.getX();
                double dz = mob.getZ() - target.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                moveMob(mob, mob.getX() + (dx / len) * 6.0, mob.getY(), mob.getZ() + (dz / len) * 6.0, moveSpeed * 1.15);
            } else if ("breacher".equals(u.roleId) && !friendly && dist <= 8.0 && u.auxCooldown <= 0) {
                u.auxCooldown = 140;
                WeatherAndBloodMoonService.applyControlledSiegeBlast(
                        ow, data, target.position(), 3.8, cfg.breacherChargeDamage(), true, "敵軍破障工兵"
                );
            } else if ("mortar".equals(u.roleId) && !friendly && !u.mortarWarningActive && dist >= 32.0 && u.auxCooldown <= 0) {
                u.auxCooldown = cfg.mortarFireIntervalTicks();
                u.mortarWarningActive = true;
                u.mortarWarningTicks = cfg.mortarWarningTicks();
                u.mortarTargetX = target.getX();
                u.mortarTargetY = target.getY();
                u.mortarTargetZ = target.getZ();
                ow.playSound(null, mob.blockPosition(), SoundEvents.FIREWORK_ROCKET_LAUNCH, SoundSource.HOSTILE, 0.9f, 0.6f);
            } else if (dist < minPrefRange && (isMarksman || isAt)) {
                double dx = mob.getX() - target.getX();
                double dz = mob.getZ() - target.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                moveMob(mob, mob.getX() + (dx / len) * 7.0, mob.getY(), mob.getZ() + (dz / len) * 7.0, moveSpeed * 1.1);
            } else if (isMarksman || isAt) {
                // Flanking lateral offset +/- 10m
                double dx = target.getX() - mob.getX();
                double dz = target.getZ() - mob.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                double side = (u.id.hashCode() & 1) == 0 ? 1.0 : -1.0;
                moveMob(mob, mob.getX() + (-dz / len) * side * 4.0, mob.getY(), mob.getZ() + (dx / len) * side * 4.0, moveSpeed * 0.9);
            }

            if (u.reloadTicks <= 0 && u.fireCooldown <= 0 && dist <= engageRange) {
                if (u.ammoInMag <= 0) {
                    u.reloadTicks = reloadTicks;
                } else if (CompanionAiService.fireTaCZBulletFaction(
                        ow, mob, target, gunId, ammoId, bulletDmg, bulletSpd, spreadDeg,
                        engageRange, isAt, isMarksman, 4.0, 16.0f, friendly
                )) {
                    u.ammoInMag--;
                    u.fireCooldown = fireInterval;
                    if (u.ammoInMag <= 0) u.reloadTicks = reloadTicks;
                } else {
                    u.fireCooldown = Math.max(6, fireInterval);
                }
            }
            return;
        }

        // Advance along warfront objective with gate transit
        Vec3 goal = resolveObjectivePos(data, u);
        if (goal != null) {
            double dSq = mob.distanceToSqr(goal.x, mob.getY(), goal.z);
            if (dSq > 16.0) {
                CompanionTacticsLogic.GateWaypoint gw = CompanionTacticsLogic.evaluateGateTransit(
                        mob.getX(), mob.getZ(), goal.x, goal.z, data.getStructureRegistry()
                );
                if (gw.needsGateTransit()) {
                    moveMob(mob, gw.x(), gw.y() > 0 ? gw.y() : mob.getY(), gw.z(), moveSpeed * 1.1);
                } else {
                    moveMob(mob, goal.x, goal.y, goal.z, moveSpeed);
                }
            } else {
                mob.getNavigation().stop();
            }
        }
    }

    private static Entity findTargetForUnit(ServerLevel ow, Mob mob, WarfrontStore.SquadUnitRecord u, double range, int tickCounter) {
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        String cachedUuid = SQUAD_FOCUS_TARGET.get(u.squadId);
        int lastTick = SQUAD_FOCUS_TICK.getOrDefault(u.squadId, -999);
        if (cachedUuid != null && (tickCounter - lastTick) < 40) {
            Entity c = findEntity(ow, cachedUuid);
            if (c != null && c.isAlive() && c.distanceToSqr(mob) <= range * range && isValidOpponent(c, friendly)) {
                return c;
            }
        }
        // Throttle full entity scan when no target was recently found (prevents 10x/sec AABB sweeps on idle squads)
        if (cachedUuid == null && (tickCounter - lastTick) < 12 && tickCounter >= lastTick) {
            return null;
        }
        AABB box = mob.getBoundingBox().inflate(range);
        Entity best = null;
        double bestD2 = Double.MAX_VALUE;
        for (Entity e : ow.getEntities(mob, box, ent -> ent.isAlive() && (ent instanceof LivingEntity || ent instanceof VehicleEntity))) {
            if (!isValidOpponent(e, friendly)) continue;
            if (e instanceof VehicleEntity ve && ve.isWreck()) continue;
            double d2 = e.distanceToSqr(mob);
            if (d2 < bestD2) {
                bestD2 = d2;
                best = e;
            }
        }
        if (best != null) {
            SQUAD_FOCUS_TARGET.put(u.squadId, best.getUUID().toString());
        } else {
            SQUAD_FOCUS_TARGET.remove(u.squadId);
        }
        SQUAD_FOCUS_TICK.put(u.squadId, tickCounter);
        return best;
    }

    private static boolean isValidOpponent(Entity e, boolean shooterIsFriendly) {
        if (e == null || BaseMerchantService.isMerchantEntity(e)) return false;
        if (shooterIsFriendly) {
            return MffsAllyFilter.isExplicitEnemy(e) && !CompanionAiService.isFriendlyEntity(e);
        }
        return CompanionAiService.isFriendlyEntity(e) && !MffsAllyFilter.isExplicitEnemy(e);
    }

    private static Vec3 resolveObjectivePos(CampaignSavedData data, WarfrontStore.SquadUnitRecord u) {
        // Daytime HVT contract targets hold their assigned contract site instead of marching onto HQ!
        if (u.isContractTarget) {
            WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
            if (cs.active) {
                return new Vec3(cs.targetX + 0.5, cs.targetY + 1.0, cs.targetZ + 0.5);
            }
            return new Vec3(u.x, u.y, u.z);
        }
        StructureRegistry reg = data.getStructureRegistry();
        if (u.targetOutpostId != null && !u.targetOutpostId.isBlank() && !"hq".equals(u.targetOutpostId)) {
            StructureRegistry.StructureEntry op = reg.get(u.targetOutpostId);
            if (op != null) return new Vec3((op.minX() + op.maxX()) * 0.5, op.originY() + 1.0, (op.minZ() + op.maxZ()) * 0.5);
        }
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return null;
        return new Vec3(hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5);
    }

    private static String resolveFriendlyOrderTargetId(CampaignSavedData data, WarfrontStore ws) {
        return switch (ws.getFriendlyOrder()) {
            case ASSAULT -> ws.getAssaultTargetOutpostId();
            case HOLD_OUTPOSTS -> {
                var adj = OutpostContestAndContractService.getCachedAdjacency(data);
                yield adj.borderFriendly().stream().findFirst().orElse("hq");
            }
            case DEFEND_HQ, RALLY -> "hq";
        };
    }

    private static void moveMob(Mob mob, double tx, double ty, double tz, double speed) {
        if (mob instanceof PathfinderMob pm) {
            if (!pm.getNavigation().moveTo(tx, ty, tz, 1.15)) {
                pm.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
            }
        } else {
            mob.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
        }
    }

    private static void setAttr(AttributeInstance inst, double val) {
        if (inst != null) inst.setBaseValue(val);
    }
}
