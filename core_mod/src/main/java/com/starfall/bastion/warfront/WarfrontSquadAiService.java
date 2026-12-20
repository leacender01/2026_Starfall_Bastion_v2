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
import com.starfall.bastion.logistics.ConvoyKinematicsLogic;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.OutpostLogisticsLogic;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.logistics.VehicleHooks;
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
import net.minecraft.util.Mth;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 6 Large-Scale Java Squad AI Service:
 * - Track 1: Barracks automated 3-wave rotating friendly squads (max 16), default HOLD_OUTPOSTS
 * - Track 2: Airpad-charged armored spearhead release (max 2 vehicles + escort)
 * - Dedicated SuperbWarfare kinematic vehicle takeover (STARFALL_WARFRONT_CTRL, isolated from convoys)
 * - Shared road-graph tactical routing (HQ internal roads -> 4-gate tunnel -> highway -> exterior outpost ring)
 * - Throttled infantry micro-navigation (16-tick A* cooldown + anti-stuck + 2-column formation)
 * - Standing enemy outpost garrisons (T1-T5), daytime skirmish patrols, Night Surge, and virtual road clashes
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

    private record CachedRoute(int generation, String targetKey, int roadRev, List<double[]> waypoints, long expiresAtMs) {}

    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ROUTE_GEN = new java.util.concurrent.atomic.AtomicInteger(1);
    private static final Object ROUTE_CACHE_LOCK = new Object();
    private static int routeEpoch = 1;
    private static final Map<String, Integer> IN_FLIGHT_MEMO_KEYS = new HashMap<>();
    private static final java.util.concurrent.ExecutorService ASYNC_ROUTE_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "Starfall-WarfrontRouter");
                t.setDaemon(true);
                return t;
            });
    private static final Map<String, String> SQUAD_FOCUS_TARGET = new HashMap<>();
    private static final Map<String, Integer> SQUAD_FOCUS_TICK = new HashMap<>();
    private static final Map<String, Integer> UNIT_LAST_MAT_TICK = new HashMap<>();
    private static final Map<UUID, String> VEHICLE_UUID_TO_UNIT = new ConcurrentHashMap<>();
    private static final Map<String, Long> VEHICLE_LAST_STEP_TICK = new ConcurrentHashMap<>();
    private static final Map<String, Double> VEHICLE_SPEED_MAP = new ConcurrentHashMap<>();
    private static final Map<String, CachedRoute> SQUAD_ROUTE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CachedRoute> UNIT_ROUTE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CachedRoute> ROUTE_MEMO_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_WP_IDX = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_ROUTE_GEN = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_LAST_NAV_TICK = new HashMap<>();
    private static final Map<String, double[]> UNIT_LAST_POS = new HashMap<>();
    private static final Map<String, Integer> UNIT_STUCK_SINCE_TICK = new HashMap<>();
    private static int waveCheckAccum = 0;
    private static int routePlansThisTick = 0;
    private static int navCallsThisTick = 0;
    private static int targetScansThisTick = 0;
    private static final String[] NEXT_NAV_UNIT_BY_PARITY = new String[]{"", "", "", "", "", "", "", ""};
    private static final String[] BEST_DEF_ID_BY_PARITY = new String[]{"", "", "", "", "", "", "", ""};
    private static final int[] BEST_DEF_TICK_BY_PARITY = new int[]{
            Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE,
            Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE
    };
    private static int currentSliceParity = 0;
    private static int lastSliceStride = 2;
    private static long lastVehRoutePlanGt = -999999L;
    private static Vec3 cachedHoldOutpostGoal = null;
    private static Vec3 cachedSafeHqRallyGoal = null;
    private static volatile String lastTickBreakdown = "";
    private static volatile double maxTickMsSinceReset = 0.0;
    private static long lastClashBroadcastGameTime = -999999L;
    private static String lastFlashpointLabel = "";
    private static int lastFlashpointX = 0;
    private static int lastFlashpointZ = 0;

    static {
        registerCallbacks();
    }

    private WarfrontSquadAiService() {}

    public static void registerCallbacks() {
        VehicleHooks.registerWarfrontPreTickCallback(WarfrontSquadAiService::onWarfrontVehiclePreBaseTick);
        ASYNC_ROUTE_EXEC.execute(() -> {});
    }

    public static void resetRuntime() {
        SQUAD_FOCUS_TARGET.clear();
        SQUAD_FOCUS_TICK.clear();
        UNIT_LAST_MAT_TICK.clear();
        VEHICLE_UUID_TO_UNIT.clear();
        VEHICLE_LAST_STEP_TICK.clear();
        VEHICLE_SPEED_MAP.clear();
        SQUAD_ROUTE_CACHE.clear();
        UNIT_ROUTE_CACHE.clear();
        synchronized (ROUTE_CACHE_LOCK) {
            ROUTE_MEMO_CACHE.clear();
            IN_FLIGHT_MEMO_KEYS.clear();
            routeEpoch++;
        }
        UNIT_WP_IDX.clear();
        UNIT_ROUTE_GEN.clear();
        UNIT_LAST_NAV_TICK.clear();
        UNIT_LAST_POS.clear();
        UNIT_STUCK_SINCE_TICK.clear();
        waveCheckAccum = 0;
        routePlansThisTick = 0;
        navCallsThisTick = 0;
        targetScansThisTick = 0;
        for (int s = 0; s < NEXT_NAV_UNIT_BY_PARITY.length; s++) {
            NEXT_NAV_UNIT_BY_PARITY[s] = "";
            BEST_DEF_ID_BY_PARITY[s] = "";
            BEST_DEF_TICK_BY_PARITY[s] = Integer.MAX_VALUE;
        }
        currentSliceParity = 0;
        lastSliceStride = 2;
        lastVehRoutePlanGt = -999999L;
        cachedHoldOutpostGoal = null;
        cachedSafeHqRallyGoal = null;
        lastTickBreakdown = "";
        maxTickMsSinceReset = 0.0;
        lastClashBroadcastGameTime = -999999L;
        lastFlashpointLabel = "";
        lastFlashpointX = 0;
        lastFlashpointZ = 0;
    }

    public static String getLastFlashpointSummary() {
        if (lastFlashpointLabel == null || lastFlashpointLabel.isBlank()) {
            return "無";
        }
        return lastFlashpointLabel + " (" + lastFlashpointX + ", " + lastFlashpointZ + ")";
    }

    public static String getLastTickBreakdown() {
        return lastTickBreakdown;
    }

    public static void resetMaxTickStats() {
        maxTickMsSinceReset = 0.0;
        lastTickBreakdown = "";
    }

    public static void registerVehicleBinding(UUID uuid, String unitId) {
        if (uuid != null && unitId != null && !unitId.isBlank()) {
            VEHICLE_UUID_TO_UNIT.put(uuid, unitId);
        }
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
        return resolveWalkableGroundY(ow, x, z, fallbackY);
    }

    /**
     * Headroom-safe walkable ground Y lookup that avoids snapping infantry onto HQ roofs or gate arches.
     */
    public static double resolveWalkableGroundY(ServerLevel ow, int x, int z, int refY) {
        if (ow == null) return Math.max(48, refY);
        BlockPos p = new BlockPos(x, Math.max(48, refY), z);
        if (ow.isLoaded(p)) {
            double sy = SupplyConvoyManager.scanColumnSupportY(ow, x, z, refY);
            if (Double.isFinite(sy) && sy >= 48.0 && Math.abs(sy - refY) <= 12.0) {
                return sy;
            }
            int h = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            if (h >= 48 && Math.abs(h - refY) <= 18) return h;
            if (Double.isFinite(sy) && sy >= 48.0) return sy;
        }
        return Math.max(48, refY);
    }

    public static double[] resolveOutpostExteriorPoint(
            CampaignSavedData data,
            StructureRegistry.StructureEntry op,
            double fromX,
            double fromZ,
            double standOffMeters
    ) {
        double cx = (op.minX() + op.maxX()) * 0.5 + 0.5;
        double cz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
        double cy = op.originY() + 1.0;

        if (data != null) {
            LogisticsStore.OutpostLogisticsState ls = data.getLogisticsStore().getOutpost(op.id());
            if (ls != null && (Math.abs(ls.approachX) > 1e-3 || Math.abs(ls.approachZ) > 1e-3)) {
                double d = Math.hypot(ls.approachX - cx, ls.approachZ - cz);
                if (d >= 8.0 && d <= 22.0) {
                    return new double[]{ls.approachX, cy, ls.approachZ};
                }
            }
        }
        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(op);
        double dx = fromX - cx;
        double dz = fromZ - cz;
        double len = Math.hypot(dx, dz);
        if (len < 1e-3) {
            dx = 1.0;
            dz = 0.0;
            len = 1.0;
        }
        double ux = dx / len;
        double uz = dz / len;
        double hx = 0.5 * (keep[2] - keep[0]) + 4.5;
        double hz = 0.5 * (keep[3] - keep[1]) + 4.5;
        double tx = Math.abs(ux) > 1e-4 ? hx / Math.abs(ux) : Double.MAX_VALUE;
        double tz = Math.abs(uz) > 1e-4 ? hz / Math.abs(uz) : Double.MAX_VALUE;
        double boxExit = Math.min(tx, tz);
        double minExt = Math.max(standOffMeters, boxExit);
        return new double[]{cx + ux * minExt, cy, cz + uz * minExt};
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
            double fy = resolveWalkableGroundY(ow, (int) Math.floor(fx), (int) Math.floor(fz), (int) Math.floor(oy));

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
        return spawnEnemySquad(ow, data, roles, ox, oy, oz, targetOutpostId, laneKey, isBloodMoon, isContractTarget, false);
    }

    public static int spawnEnemySquad(
            ServerLevel ow, CampaignSavedData data, List<String> roles,
            double ox, double oy, double oz, String targetOutpostId, String laneKey,
            boolean isBloodMoon, boolean isContractTarget, boolean isGarrison
    ) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        var diffPreset = StarfallConfig.get().core().difficulties().get(data.getDifficulty().id());
        double hpMult = diffPreset != null ? diffPreset.mobHpMult() : 1.0;
        String squadId = ws.allocateSquadId(isGarrison ? "gar" : "esq");
        int cap = cfg.maxActiveEnemyUnits();
        int spawned = 0;
        int day = Math.max(1, data.getDayNumber());

        for (int i = 0; i < roles.size(); i++) {
            if (!isContractTarget && ws.countAliveEnemyRegularUnits() >= cap) break;
            String roleId = roles.get(i);
            WarfrontConfig.EnemyRoleDef rDef = cfg.enemyRole(roleId);
            if (rDef == null) continue;

            double ex = ox;
            double ez = oz;
            if (isGarrison) {
                double ang = (Math.PI * 2.0 * i) / Math.max(1, roles.size());
                StructureRegistry.StructureEntry op = data.getStructureRegistry().get(laneKey);
                double[] rp = computeGarrisonRingPos(op, ox, oz, ang);
                ex = rp[0];
                ez = rp[1];
            } else {
                ex = ox + ((i % 2) - 0.5) * 3.0;
                ez = oz + ((i / 2) - 0.5) * 3.0;
                StructureRegistry.StructureEntry opKeep = (laneKey != null && !laneKey.isEmpty()) ? data.getStructureRegistry().get(laneKey) : null;
                if (opKeep != null && (opKeep.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                        || opKeep.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY)) {
                    double[] pushed = pushOutsideOutpostKeepout(opKeep, ex, ez, 2.0);
                    ex = pushed[0];
                    ez = pushed[1];
                }
            }
            double ey = resolveWalkableGroundY(ow, (int) Math.floor(ex), (int) Math.floor(ez), (int) Math.floor(oy));
            double maxHp = rDef.maxHp() * hpMult * (isContractTarget && i == 0 ? 1.8 : 1.0);

            WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId(isGarrison ? "eg" : "eu"));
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
            u.isGarrison = isGarrison;
            u.alive = true;
            u.createdDay = day;

            String label = u.isHvtCommander ? "§4[HVT 指揮官]" : (isGarrison ? "§c[駐軍] " + rDef.label() : rDef.label());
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
        u.y = resolveWalkableGroundY(ow, (int) Math.floor(u.x), (int) Math.floor(u.z), (int) Math.floor(u.y));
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
            String prefix = u.isBloodMoonUnit ? "§4[血月] " : (u.isGarrison ? "" : "§c[敵軍] ");
            npc.setCustomName(Component.literal(prefix + label));
        }
        npc.setCustomNameVisible(true);
        if (npc instanceof Mob mob) {
            mob.setPersistenceRequired();
            mob.setCanPickUpLoot(false);
            setAttr(mob.getAttribute(Attributes.STEP_HEIGHT), 1.25);
            mob.goalSelector.removeAllGoals(g -> true);
            mob.targetSelector.removeAllGoals(g -> true);
            setAttr(mob.getAttribute(Attributes.MAX_HEALTH), maxHp);
            setAttr(mob.getAttribute(Attributes.ARMOR), armor);
            setAttr(mob.getAttribute(Attributes.MOVEMENT_SPEED), speed);
            setAttr(mob.getAttribute(Attributes.FOLLOW_RANGE), 42.0);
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
            u.y = Math.max(63.0, resolveWalkableGroundY(ow, (int) Math.floor(u.x), (int) Math.floor(u.z), 63));
        } else if (!u.isAirborne) {
            u.y = resolveWalkableGroundY(ow, (int) Math.floor(u.x), (int) Math.floor(u.z), (int) Math.floor(u.y));
        }
        ResourceLocation rl = ResourceLocation.tryParse(u.entityType);
        if (rl == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(rl)) return null;
        EntityType<?> et = BuiltInRegistries.ENTITY_TYPE.get(rl);
        Entity veh = et.create(ow);
        if (veh == null) return null;

        veh.moveTo(u.x, u.y, u.z, u.headingYaw, 0.0f);
        veh.setNoGravity(true);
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
        if (veh instanceof ConvoyVehicleAccess acc) {
            // Strictly isolated warfront flag — NEVER set starfall$setConvoyControlled(true)!
            acc.starfall$setWarfrontControlled(true);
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
        VEHICLE_UUID_TO_UNIT.put(veh.getUUID(), u.id);
        return veh;
    }

    public static void cleanupUnitCaches(String unitId, String entityUuid) {
        if (unitId != null) {
            UNIT_LAST_MAT_TICK.remove(unitId);
            VEHICLE_LAST_STEP_TICK.remove(unitId);
            VEHICLE_SPEED_MAP.remove(unitId);
            UNIT_ROUTE_CACHE.remove(unitId);
            UNIT_WP_IDX.remove(unitId);
            UNIT_ROUTE_GEN.remove(unitId);
            UNIT_LAST_NAV_TICK.remove(unitId);
            UNIT_LAST_POS.remove(unitId);
            UNIT_STUCK_SINCE_TICK.remove(unitId);
        }
        if (entityUuid != null && !entityUuid.isBlank()) {
            try {
                VEHICLE_UUID_TO_UNIT.remove(UUID.fromString(entityUuid));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    public static void invalidateSquadRoute(String squadId) {
        if (squadId != null) SQUAD_ROUTE_CACHE.remove(squadId);
    }

    public static void invalidateAllRoutes() {
        SQUAD_ROUTE_CACHE.clear();
        UNIT_ROUTE_CACHE.clear();
        synchronized (ROUTE_CACHE_LOCK) {
            ROUTE_MEMO_CACHE.clear();
            IN_FLIGHT_MEMO_KEYS.clear();
            routeEpoch++;
        }
        UNIT_WP_IDX.clear();
        UNIT_ROUTE_GEN.clear();
        cachedHoldOutpostGoal = null;
        cachedSafeHqRallyGoal = null;
    }

    public static void discardUnitEntity(ServerLevel ow, WarfrontStore ws, WarfrontStore.SquadUnitRecord u) {
        if (u == null) return;
        cleanupUnitCaches(u.id, u.entityUuid);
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

    // --- Per-Tick Kinematic Takeover for Warfront Vehicles (SuperbWarfareVehicleMixin) ---

    private static void onWarfrontVehiclePreBaseTick(Entity veh) {
        if (veh == null || !(veh.level() instanceof ServerLevel ow)) return;
        if (ow != ow.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() != CampaignPhase.ACTIVE || data.getPendingDawnRestoreDay() > 0) return;

        String uid = VEHICLE_UUID_TO_UNIT.get(veh.getUUID());
        if (uid == null) {
            uid = extractUnitId(veh);
            if (uid != null) VEHICLE_UUID_TO_UNIT.put(veh.getUUID(), uid);
        }
        if (uid == null) return;
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord u = ws.getUnit(uid);
        if (u == null || !u.alive || !u.isVehicle) {
            VEHICLE_UUID_TO_UNIT.remove(veh.getUUID());
            return;
        }
        long gt = ow.getGameTime();
        Long lastGt = VEHICLE_LAST_STEP_TICK.get(uid);
        if (lastGt != null && lastGt == gt) return;
        VEHICLE_LAST_STEP_TICK.put(uid, gt);

        if (veh instanceof VehicleEntity ve && ve.isWreck()) {
            WarfrontManager.handleWarfrontVehicleDestroyed(ve);
            return;
        }

        double curSpd = VEHICLE_SPEED_MAP.getOrDefault(uid, 0.0);
        if (u.isAirborne) {
            SiteAnchor hq = data.getHqAnchor();
            double cx = hq != null ? hq.x() + 0.5 : u.x;
            double cz = hq != null ? hq.z() + 0.5 : u.z;
            double targetAlt = (hq != null ? hq.y() : 64) + 17.0;
            double angle = (gt * 0.015) + u.id.hashCode() * 0.1;
            double tx = cx + Math.cos(angle) * 42.0;
            double tz = cz + Math.sin(angle) * 42.0;
            double dx = tx - veh.getX();
            double dy = targetAlt - veh.getY();
            double dz = tz - veh.getZ();
            double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double step = Math.min(dist, 0.34);
            if (dist > 0.1) {
                u.x = veh.getX() + (dx / dist) * step;
                u.y = veh.getY() + (dy / dist) * step;
                u.z = veh.getZ() + (dz / dist) * step;
                u.headingYaw = (float) Math.toDegrees(Math.atan2(-(cx - u.x), cz - u.z));
            }
            veh.setPos(u.x, u.y, u.z);
            veh.setYRot(u.headingYaw);
            veh.setDeltaMovement(0.0, 0.0, 0.0);
            veh.fallDistance = 0.0f;
            return;
        }

        Vec3 goal = resolveObjectivePos(data, u);
        if (goal == null) return;

        if (u.isNaval) {
            double dx = goal.x - u.x;
            double dz = goal.z - u.z;
            double dist = Math.hypot(dx, dz);
            if (dist > 14.0) {
                double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
                double diff = ConvoyKinematicsLogic.wrapDeg(targetYaw - u.headingYaw);
                u.headingYaw = (float) (u.headingYaw + Math.max(-4.5, Math.min(4.5, diff)));
                double rad = Math.toRadians(u.headingYaw);
                double spd = 0.24;
                double nx = u.x - Math.sin(rad) * spd;
                double nz = u.z + Math.cos(rad) * spd;
                BlockPos wCheck = new BlockPos(Mth.floor(nx), 62, Mth.floor(nz));
                BlockPos airCheck = new BlockPos(Mth.floor(nx), 63, Mth.floor(nz));
                boolean isOpenWater = !ow.isLoaded(wCheck)
                        || (ow.getBlockState(wCheck).liquid() && !ow.getBlockState(airCheck).blocksMotion());
                if (isOpenWater) {
                    u.x = nx;
                    u.z = nz;
                    u.y = 63.0;
                    curSpd = spd;
                } else {
                    curSpd = 0.0;
                }
            } else {
                curSpd = 0.0;
            }
            VEHICLE_SPEED_MAP.put(uid, curSpd);
            veh.setPos(u.x, u.y, u.z);
            veh.setYRot(u.headingYaw);
            veh.setDeltaMovement(0.0, 0.0, 0.0);
            veh.setOnGround(true);
            veh.fallDistance = 0.0f;
            return;
        }

        // Ground armored vehicle: follow shared road-graph tactical route with pure-pursuit & combat hold
        List<double[]> route = getOrBuildUnitRoute(ow, data, u, goal);
        if (route.isEmpty()) {
            // Hold stationary when route is unavailable — NEVER drive straight through walls!
            curSpd = Math.max(0.0, curSpd - 0.04);
            VEHICLE_SPEED_MAP.put(uid, curSpd);
            veh.setDeltaMovement(0.0, 0.0, 0.0);
            veh.setXRot(0.0f);
            return;
        }
        int wpIdx = Math.min(Math.max(0, UNIT_WP_IDX.getOrDefault(u.id, 0)), route.size() - 1);
        while (wpIdx < route.size() - 1) {
            double[] wp = route.get(wpIdx);
            if (Math.hypot(wp[0] - u.x, wp[2] - u.z) <= 5.5) {
                wpIdx++;
            } else {
                break;
            }
        }
        UNIT_WP_IDX.put(uid, wpIdx);
        double[] prevWp = wpIdx > 0 ? route.get(wpIdx - 1) : new double[]{u.x, u.y, u.z};
        double[] targetWp = route.get(wpIdx);
        double dGoal = Math.hypot(targetWp[0] - u.x, targetWp[2] - u.z);
        boolean atEnd = wpIdx >= Math.max(0, route.size() - 1) && dGoal <= 10.0;

        // Combat firing hold when opponent within 26m
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        double desiredSpeed = atEnd ? 0.0 : 0.25;
        String cachedTargetUuid = SQUAD_FOCUS_TARGET.get(u.squadId);
        if (cachedTargetUuid != null) {
            Entity tEnt = findEntity(ow, cachedTargetUuid);
            if (tEnt != null && isValidOpponent(tEnt, friendly) && tEnt.distanceToSqr(veh) <= 26.0 * 26.0) {
                desiredSpeed = 0.0;
            }
        }

        // Longitudinal spacing vs other warfront vehicles & Phase 3 supply convoys (8.5m)
        if (desiredSpeed > 0.0) {
            double rad = Math.toRadians(u.headingYaw);
            double fx = -Math.sin(rad);
            double fz = Math.cos(rad);
            for (WarfrontStore.SquadUnitRecord other : ws.allUnits()) {
                if (!other.alive || !other.isVehicle || other.isAirborne || other.id.equals(u.id)) continue;
                double ox = other.x - u.x;
                double oz = other.z - u.z;
                double dist = Math.hypot(ox, oz);
                if (dist < 8.5 && (ox * fx + oz * fz) > 0.5) {
                    desiredSpeed = 0.0;
                    break;
                }
            }
            if (desiredSpeed > 0.0) {
                for (LogisticsStore.ConvoyMissionRecord cm : data.getLogisticsStore().allConvoys()) {
                    if (cm.virtualMode || cm.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) continue;
                    double ox = cm.x - u.x;
                    double oz = cm.z - u.z;
                    double dist = Math.hypot(ox, oz);
                    if (dist < 8.5 && (ox * fx + oz * fz) > 0.5) {
                        desiredSpeed = 0.0;
                        break;
                    }
                }
            }
        }

        double steerDeg = 0.0;
        if (!atEnd && dGoal > 0.8) {
            double targetYaw = Math.toDegrees(Math.atan2(-(targetWp[0] - u.x), targetWp[2] - u.z));
            double diff = ConvoyKinematicsLogic.wrapDeg(targetYaw - u.headingYaw);
            steerDeg = Math.max(-28.0, Math.min(28.0, diff));
            double maxTurn = desiredSpeed > 0.01 ? 5.5 : 3.5;
            u.headingYaw = (float) (u.headingYaw + Math.max(-maxTurn, Math.min(maxTurn, diff)));
            if (Math.abs(diff) > 55.0) {
                desiredSpeed = Math.min(desiredSpeed, 0.06);
            }
        }

        if (curSpd < desiredSpeed) {
            curSpd = Math.min(desiredSpeed, curSpd + 0.025);
        } else {
            curSpd = Math.max(desiredSpeed, curSpd - 0.04);
        }
        VEHICLE_SPEED_MAP.put(uid, curSpd);

        if (curSpd > 0.005) {
            double rad = Math.toRadians(u.headingYaw);
            u.x += -Math.sin(rad) * curSpd;
            u.z += Math.cos(rad) * curSpd;
        }
        boolean onUnbuilt = SupplyConvoyManager.isPointOnUnbuiltRoad(data.getStructureRegistry(), u.x, u.z);
        double supportY = SupplyConvoyManager.stepSmoothSupportY(ow, u.x, u.z, u.headingYaw, u.y);
        if (onUnbuilt) {
            double segLen = Math.max(1e-3, Math.hypot(targetWp[0] - prevWp[0], targetWp[2] - prevWp[2]));
            double along = ((u.x - prevWp[0]) * (targetWp[0] - prevWp[0]) + (u.z - prevWp[2]) * (targetWp[2] - prevWp[2])) / (segLen * segLen);
            double t = Math.max(0.0, Math.min(1.0, along));
            double interpY = prevWp[1] + (targetWp[1] - prevWp[1]) * t;
            u.y = u.y + 0.35 * (interpY - u.y);
        } else {
            u.y = supportY;
        }

        veh.setPos(u.x, u.y, u.z);
        veh.setYRot(u.headingYaw);
        if (curSpd > 0.02) {
            double rad = Math.toRadians(u.headingYaw);
            double fx = -Math.sin(rad);
            double fz = Math.cos(rad);
            double fy = SupplyConvoyManager.scanColumnSupportY(ow, Mth.floor(u.x + fx * 1.15), Mth.floor(u.z + fz * 1.15), u.y);
            double ry = SupplyConvoyManager.scanColumnSupportY(ow, Mth.floor(u.x - fx * 1.15), Mth.floor(u.z - fz * 1.15), u.y);
            float tPitch = 0.0f;
            if (Math.abs(fy - ry) <= 0.85 && Math.abs(fy - u.y) <= 1.2 && Math.abs(ry - u.y) <= 1.2) {
                tPitch = (float) Math.max(-7.0, Math.min(7.0, Math.toDegrees(Math.atan2(fy - ry, 2.3))));
            }
            float prev = veh.getXRot();
            veh.setXRot(prev + 0.25f * (tPitch - prev));
        } else {
            veh.setXRot(0.0f);
        }
        veh.setDeltaMovement(0.0, 0.0, 0.0);
        veh.setOnGround(true);
        veh.fallDistance = 0.0f;
        if (veh instanceof VehicleEntity ve) {
            if (curSpd > 0.01) {
                float wd = (float) (curSpd * 0.42);
                ve.setLeftWheelRot(ve.getLeftWheelRot() + wd);
                ve.setRightWheelRot(ve.getRightWheelRot() + wd);
            }
            ve.setRudderRot((float) (steerDeg / 28.0));
        }
    }

    // --- Main Sliced Tick (< 3ms/tick budget) ---

    public static void tick(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int tickCounter, boolean paused) {
        if (paused) return;
        long tStart = System.nanoTime();
        routePlansThisTick = 0;
        navCallsThisTick = 0;
        targetScansThisTick = 0;
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry reg = data.getStructureRegistry();
        boolean gridOnline = PowerGridLogic.isGridOnline(data.getDefenseStore().getPower());
        boolean barracksDisabled = ws.isStructureDisabled("barracks_quarters");

        // 1. Staggered periodic director checks (each step runs once per 20 ticks = 1s on different ticks!)
        waveCheckAccum++;
        String dirTag = "none";
        if (waveCheckAccum == 4) {
            dirTag = "hold_goal";
            refreshCachedHoldOutpostGoal(data);
        } else if (waveCheckAccum == 8) {
            dirTag = "barracks_wave";
            stepFriendlyBarracksAutoWave(srv, ow, data, cfg, gridOnline && !barracksDisabled);
        } else if (waveCheckAccum == 12) {
            dirTag = "enemy_garrison";
            stepEnemyOutpostGarrisons(srv, ow, data, cfg);
        } else if (waveCheckAccum == 16) {
            dirTag = "day_skirmish";
            stepDaytimeFrontlineSkirmish(srv, ow, data, cfg);
        } else if (waveCheckAccum >= 20) {
            dirTag = "charge_surge_clash";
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
            stepNightFrontlineSurge(srv, ow, data, cfg);
            stepVirtualFrontlineClash(srv, ow, data);
        }
        long tDir = System.nanoTime();

        // 2. Sliced AI update across all alive warfront units
        List<WarfrontStore.SquadUnitRecord> list = ws.allUnitsSnapshot();
        if (list.isEmpty()) return;

        int stride = Math.max(1, Math.min(NEXT_NAV_UNIT_BY_PARITY.length, cfg.aiTickSliceStride()));
        if (stride != lastSliceStride) {
            for (int s = 0; s < NEXT_NAV_UNIT_BY_PARITY.length; s++) {
                NEXT_NAV_UNIT_BY_PARITY[s] = "";
                BEST_DEF_ID_BY_PARITY[s] = "";
                BEST_DEF_TICK_BY_PARITY[s] = Integer.MAX_VALUE;
            }
            lastSliceStride = stride;
        }
        currentSliceParity = Math.floorMod(tickCounter, stride);
        BEST_DEF_ID_BY_PARITY[currentSliceParity] = "";
        BEST_DEF_TICK_BY_PARITY[currentSliceParity] = Integer.MAX_VALUE;
        double matR2 = cfg.materializeRadius() * cfg.materializeRadius();
        double dematR2 = cfg.dematerializeRadius() * cfg.dematerializeRadius();
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();

        int listSize = list.size();
        for (int idx = 0; idx < listSize; idx++) {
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
                            if (er != null) {
                                String lbl = u.isHvtCommander ? "§4[HVT 指揮官]" : (u.isGarrison ? "§c[駐軍] " + er.label() : er.label());
                                ent = materializeInfantry(ow, data, u, lbl, u.maxHp, er.armor(), er.moveSpeed(), er.gunId(), false);
                            }
                        }
                        u.virtualized = (ent == null);
                    }
                }
            }

            if (ent == null) {
                stepVirtualMovement(ow, data, u, stride);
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
                stepVehicleCombat(ow, data, ent, u);
            } else if (ent instanceof Mob mob) {
                stepInfantryUnit(ow, data, mob, u, cfg, tickCounter, stride);
            }
        }
        NEXT_NAV_UNIT_BY_PARITY[currentSliceParity] = BEST_DEF_ID_BY_PARITY[currentSliceParity];
        double totalMs = (System.nanoTime() - tStart) / 1_000_000.0;
        double dirMs = (tDir - tStart) / 1_000_000.0;
        if (totalMs >= maxTickMsSinceReset) {
            maxTickMsSinceReset = totalMs;
            lastTickBreakdown = String.format(java.util.Locale.ROOT,
                    "max=%.3fms dir[%s]=%.3fms ai=%.3fms units=%d routePlans=%d nav=%d scans=%d graphReady=%s",
                    totalMs, dirTag, dirMs, Math.max(0.0, totalMs - dirMs),
                    list.size(), routePlansThisTick, navCallsThisTick, targetScansThisTick, SupplyConvoyManager.isRoadGraphCacheReady());
        }
        if (totalMs > 2.8) {
            LOGGER.warn("[StarfallWarfrontAI] Slow tick #{} {}", tickCounter, lastTickBreakdown);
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
        double[] stage = SupplyConvoyManager.resolveSafeHqRoadStaging(data, barracks, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, false);
        String target = resolveFriendlyOrderTargetId(data, ws);
        int n = spawnFriendlySquad(ow, data, roles, stage[0], stage[1], stage[2], target, false);
        if (n > 0) {
            ws.setFriendlyWaveCycleIndex(ws.getFriendlyWaveCycleIndex() + 1);
            ws.setFriendlyWaveCooldownTicks(cfg.friendlyWaveIntervalSeconds() * 20);
            data.setDirty();
        }
    }

    /**
     * Spawns standing daytime+nighttime garrisons at OUTPOST_ENEMY sites when approached,
     * preventing players from walking into empty T1-T5 enemy outposts for free captures.
     */
    private static void stepEnemyOutpostGarrisons(
            MinecraftServer srv, ServerLevel ow, CampaignSavedData data, WarfrontConfig cfg
    ) {
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry reg = data.getStructureRegistry();
        long now = ow.getGameTime();
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();

        for (WarfrontStore.OutpostWarState st : ws.allOutposts()) {
            if (st.owner != WarfrontStore.Faction.ENEMY) continue;
            StructureRegistry.StructureEntry op = reg.get(st.outpostId);
            if (op == null) continue;
            double cx = (op.minX() + op.maxX()) * 0.5;
            double cz = (op.minZ() + op.maxZ()) * 0.5;

            double nearestDistSq = Double.MAX_VALUE;
            for (ServerPlayer sp : players) {
                if (!sp.isAlive() || sp.level() != ow) continue;
                double d2 = (sp.getX() - cx) * (sp.getX() - cx) + (sp.getZ() - cz) * (sp.getZ() - cz);
                if (d2 < nearestDistSq) nearestDistSq = d2;
            }
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!u.alive || u.faction != WarfrontStore.Faction.FRIENDLY) continue;
                double d2 = (u.x - cx) * (u.x - cx) + (u.z - cz) * (u.z - cz);
                if (d2 < nearestDistSq) nearestDistSq = d2;
            }

            int aliveGar = ws.countAliveGarrisonForOutpost(st.outpostId);
            if (aliveGar == 0) {
                if (nearestDistSq <= 160.0 * 160.0
                        && now >= st.garrisonCooldownUntilGameTime
                        && ws.countAliveEnemyRegularUnits() < cfg.maxActiveEnemyUnits() - 2) {
                    List<String> roles = WarfrontDirectorLogic.selectGarrisonRolesForTier(st.tier);
                    spawnEnemySquad(ow, data, roles, cx, op.originY() + 1.0, cz, st.outpostId, st.outpostId, false, false, true);
                }
            } else if (nearestDistSq > 210.0 * 210.0) {
                // Recycle unengaged full-HP garrison cleanly when everyone leaves (no cooldown triggered)
                boolean anyDamaged = false;
                for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                    if (u.alive && u.isGarrison && st.outpostId.equals(u.laneKey) && u.hp < u.maxHp - 0.5f) {
                        anyDamaged = true;
                        break;
                    }
                }
                if (!anyDamaged) {
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.alive && u.isGarrison && st.outpostId.equals(u.laneKey)) {
                            discardUnitEntity(ow, ws, u);
                            ws.removeUnit(u.id);
                        }
                    }
                    data.setDirty();
                }
            }
        }
    }

    /**
     * Daytime skirmish patrols along the active frontline road so tug-of-war clashes remain visible during the day.
     */
    private static void stepDaytimeFrontlineSkirmish(
            MinecraftServer srv, ServerLevel ow, CampaignSavedData data, WarfrontConfig cfg
    ) {
        long tod = Math.floorMod(ow.getDayTime(), 24000L);
        boolean isDay = tod < 12500L || tod >= 23500L;
        if (!isDay) return;

        WarfrontStore ws = data.getWarfrontStore();
        int cd = ws.getDaytimeSkirmishCooldownTicks();
        if (cd > 0) {
            ws.setDaytimeSkirmishCooldownTicks(Math.max(0, cd - 20));
            return;
        }
        if (ws.countAliveEnemyRegularUnits() > cfg.maxActiveEnemyUnits() - 6) {
            ws.setDaytimeSkirmishCooldownTicks(200);
            return;
        }
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return;
        WarfrontDirectorLogic.AdjacencyResult adj = OutpostContestAndContractService.getCachedAdjacency(data);
        WarfrontDirectorLogic.FrontlinePair pair = WarfrontDirectorLogic.pickActiveFrontlinePair(
                adj, data.getStructureRegistry(), ws, hq.x(), hq.z()
        );
        if (pair.friendlyOutpostId().isEmpty() || pair.enemyOutpostId().isEmpty()) {
            ws.setDaytimeSkirmishCooldownTicks(200);
            return;
        }
        StructureRegistry.StructureEntry eOp = data.getStructureRegistry().get(pair.enemyOutpostId());
        StructureRegistry.StructureEntry fOp = data.getStructureRegistry().get(pair.friendlyOutpostId());
        if (eOp == null || fOp == null) return;

        double fcx = (fOp.minX() + fOp.maxX()) * 0.5;
        double fcz = (fOp.minZ() + fOp.maxZ()) * 0.5;
        double[] ext = resolveOutpostExteriorPoint(data, eOp, fcx, fcz, 14.0);
        List<String> roles = List.of("rifleman", "rifleman", "heavy");
        double sy = resolveWalkableGroundY(ow, (int) Math.floor(ext[0]), (int) Math.floor(ext[2]), eOp.originY() + 1);
        int spawned = spawnEnemySquad(ow, data, roles, ext[0], sy, ext[2], pair.friendlyOutpostId(), pair.enemyOutpostId(), false, false, false);
        if (spawned > 0) {
            ws.setDaytimeSkirmishCooldownTicks(1000); // 50s daytime cadence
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
        SiteAnchor hq = data.getHqAnchor();
        int hqX = hq != null ? hq.x() : 0;
        int hqZ = hq != null ? hq.z() : 0;
        WarfrontDirectorLogic.AdjacencyResult adj = OutpostContestAndContractService.getCachedAdjacency(data);
        String targetFriendly = WarfrontDirectorLogic.pickPriorityCounterattackTarget(adj.borderFriendly(), ws, ow.getGameTime());
        WarfrontDirectorLogic.FrontlinePair fallbackPair = WarfrontDirectorLogic.pickActiveFrontlinePair(adj, data.getStructureRegistry(), ws, hqX, hqZ);
        if (targetFriendly == null) {
            // Keep visible night frontline pressure even while friendly outposts are in post-capture grace
            // (contest grace period still prevents premature ownership loss!)
            targetFriendly = fallbackPair.friendlyOutpostId();
        }
        if (targetFriendly == null || targetFriendly.isEmpty()) {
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
            spawnEnemyOp = !fallbackPair.enemyOutpostId().isEmpty()
                    ? fallbackPair.enemyOutpostId()
                    : adj.borderEnemy().stream().findFirst().orElse(null);
        }
        if (spawnEnemyOp == null) return;

        StructureRegistry.StructureEntry opE = data.getStructureRegistry().get(spawnEnemyOp);
        StructureRegistry.StructureEntry opF = data.getStructureRegistry().get(targetFriendly);
        if (opE == null) return;
        double heat = ws.getOutpost(targetFriendly) != null ? ws.getOutpost(targetFriendly).laneHeat : 0.0;
        int heatLv = WarfrontDirectorLogic.laneHeatLevel(heat, cfg);

        List<String> roles = switch (heatLv) {
            case 3 -> List.of("heavy", "at", "marksman", "breacher", "mortar");
            case 2 -> List.of("rifleman", "heavy", "marksman", "at");
            default -> List.of("rifleman", "rifleman", "heavy", "breacher");
        };
        double fcx = opF != null ? (opF.minX() + opF.maxX()) * 0.5 : hqX;
        double fcz = opF != null ? (opF.minZ() + opF.maxZ()) * 0.5 : hqZ;
        double[] ext = resolveOutpostExteriorPoint(data, opE, fcx, fcz, 15.0);
        double sy = resolveWalkableGroundY(ow, (int) Math.floor(ext[0]), (int) Math.floor(ext[2]), opE.originY() + 1);
        spawnEnemySquad(ow, data, roles, ext[0], sy, ext[2], targetFriendly, spawnEnemyOp, false, false, false);

        if (heatLv >= 3 && ow.random.nextDouble() < cfg.nightSurgeArmorBonusChance()) {
            double ecx = (opE.minX() + opE.maxX()) * 0.5 + 0.5;
            double ecz = (opE.minZ() + opE.maxZ()) * 0.5 + 0.5;
            double rx = ext[0] - ecx;
            double rz = ext[2] - ecz;
            double rLen = Math.max(1e-3, Math.hypot(rx, rz));
            double vx = ext[0] + (-rz / rLen) * 4.5;
            double vz = ext[2] + (rx / rLen) * 4.5;
            double[] pushed = pushOutsideOutpostKeepout(opE, vx, vz, 3.0);
            vx = pushed[0];
            vz = pushed[1];
            double vy = resolveWalkableGroundY(ow, (int) Math.floor(vx), (int) Math.floor(vz), opE.originY() + 1);
            spawnEnemyVehicle(ow, data, "superbwarfare:sodayo_pick_up_hmg", vx, vy, vz, false, false, false, spawnEnemyOp, targetFriendly);
        }
        int nextInterval = (int) Math.round(1200 / Math.max(1.0, cfg.nightSurgeSpawnMult()));
        ws.setNightSurgeCooldownTicks(ws.getWeather().bloodMoonActive ? Math.max(400, nextInterval / 2) : nextInterval);
        data.setDirty();
    }

    /**
     * Resolves off-screen (>152m) clashes between opposing virtualized units on the highway
     * so frontline battles visibly rage instead of opposing units passing right through each other.
     */
    private static void stepVirtualFrontlineClash(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        WarfrontStore ws = data.getWarfrontStore();
        List<WarfrontStore.SquadUnitRecord> friendlies = new ArrayList<>();
        List<WarfrontStore.SquadUnitRecord> enemies = new ArrayList<>();
        for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
            if (!u.alive || !u.virtualized) continue;
            if (u.faction == WarfrontStore.Faction.FRIENDLY) friendlies.add(u);
            else enemies.add(u);
        }
        if (friendlies.isEmpty() || enemies.isEmpty()) return;

        double clashR2 = 22.0 * 22.0;
        boolean dirty = false;
        WarfrontStore.SquadUnitRecord clashSample = null;
        for (WarfrontStore.SquadUnitRecord f : friendlies) {
            if (!f.alive) continue;
            for (WarfrontStore.SquadUnitRecord e : enemies) {
                if (!e.alive) continue;
                double d2 = (f.x - e.x) * (f.x - e.x) + (f.z - e.z) * (f.z - e.z);
                if (d2 <= clashR2) {
                    float fDmg = f.isVehicle ? 5.0f : 2.5f;
                    float eDmg = e.isVehicle ? 5.0f : 2.5f;
                    e.hp -= fDmg;
                    f.hp -= eDmg;
                    dirty = true;
                    if (clashSample == null) clashSample = f;
                    if (e.hp <= 0.0f) {
                        e.alive = false;
                        cleanupUnitCaches(e.id, e.entityUuid);
                        ws.removeUnit(e.id);
                        data.getLedger().grantTeamTreasuryCredits(6L);
                        if (e.isGarrison && ws.countAliveGarrisonForOutpost(e.laneKey) == 0) {
                            WarfrontStore.OutpostWarState op = ws.getOutpost(e.laneKey);
                            if (op != null) op.garrisonCooldownUntilGameTime = ow.getGameTime() + 20L * 180L;
                        }
                        if (e.isContractTarget) {
                            OutpostContestAndContractService.onContractTargetKilled(srv, ow, data);
                        }
                    }
                    if (f.hp <= 0.0f) {
                        f.alive = false;
                        cleanupUnitCaches(f.id, f.entityUuid);
                        ws.removeUnit(f.id);
                        break;
                    }
                    break;
                }
            }
        }
        if (clashSample != null) {
            maybeAnnounceClash(srv, ow, clashSample.targetOutpostId, (int) Math.floor(clashSample.x), (int) Math.floor(clashSample.z));
        }
        if (dirty) data.setDirty();
    }

    private static void maybeAnnounceClash(MinecraftServer srv, ServerLevel ow, String label, int x, int z) {
        String loc = (label == null || label.isBlank() || "hq".equals(label)) ? "前線公路" : label;
        lastFlashpointLabel = loc;
        lastFlashpointX = x;
        lastFlashpointZ = z;
        long now = ow.getGameTime();
        if (now - lastClashBroadcastGameTime >= 1200L) {
            lastClashBroadcastGameTime = now;
            srv.getPlayerList().broadcastSystemMessage(Component.literal(
                    "§e[前線拉鋸交火] §f我方兵營小隊與敵軍部隊正於 §6" + loc + " §f戰線公路交戰（座標 " + x + ", " + z + "）！"
            ), false);
        }
    }

    private static void stepVirtualMovement(ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u, int stride) {
        // Hold still if an opposing virtualized unit is within 22m clash range
        WarfrontStore ws = data.getWarfrontStore();
        for (WarfrontStore.SquadUnitRecord other : ws.allUnits()) {
            if (!other.alive || !other.virtualized || other.faction == u.faction) continue;
            double d2 = (other.x - u.x) * (other.x - u.x) + (other.z - u.z) * (other.z - u.z);
            if (d2 <= 22.0 * 22.0) return;
        }
        Vec3 goal = resolveObjectivePos(data, u);
        if (goal == null) return;
        List<double[]> route = u.isVehicle ? getOrBuildUnitRoute(ow, data, u, goal) : getOrBuildSquadRoute(ow, data, u, goal);
        if (route.isEmpty()) return;
        int wpIdx = Math.min(Math.max(0, UNIT_WP_IDX.getOrDefault(u.id, 0)), route.size() - 1);
        double[] wp = route.get(wpIdx);
        double dx = wp[0] - u.x;
        double dz = wp[2] - u.z;
        double dist = Math.hypot(dx, dz);
        if (dist <= 4.0) {
            if (wpIdx < route.size() - 1) {
                UNIT_WP_IDX.put(u.id, wpIdx + 1);
            }
            return;
        }
        double step = Math.min(dist, (u.isVehicle ? 0.36 : 0.20) * stride);
        u.x += (dx / dist) * step;
        u.z += (dz / dist) * step;
        u.y = wp[1];
        u.headingYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    private static void stepVehicleCombat(ServerLevel ow, CampaignSavedData data, Entity ent, WarfrontStore.SquadUnitRecord u) {
        if (u.fireCooldown > 0) return;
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
            SQUAD_FOCUS_TARGET.put(u.squadId, best.getUUID().toString());
            SQUAD_FOCUS_TICK.put(u.squadId, ow.getServer().getTickCount());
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
            maybeAnnounceClash(ow.getServer(), ow, u.targetOutpostId, (int) Math.floor(ent.getX()), (int) Math.floor(ent.getZ()));
        } else {
            u.fireCooldown = 16;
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
            maybeAnnounceClash(ow.getServer(), ow, u.targetOutpostId, (int) Math.floor(mob.getX()), (int) Math.floor(mob.getZ()));

            // Retreat / flank micro-navigation (throttled)
            if (u.hp < u.maxHp * 0.35f && !isAt && !"breacher".equals(u.roleId)) {
                double dx = mob.getX() - target.getX();
                double dz = mob.getZ() - target.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                moveMobThrottled(ow, mob, u, mob.getX() + (dx / len) * 6.0, mob.getY(), mob.getZ() + (dz / len) * 6.0, moveSpeed * 1.15, tickCounter, false);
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
                moveMobThrottled(ow, mob, u, mob.getX() + (dx / len) * 7.0, mob.getY(), mob.getZ() + (dz / len) * 7.0, moveSpeed * 1.1, tickCounter, false);
            } else if (isMarksman || isAt) {
                double dx = target.getX() - mob.getX();
                double dz = target.getZ() - mob.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                double side = (u.id.hashCode() & 1) == 0 ? 1.0 : -1.0;
                moveMobThrottled(ow, mob, u, mob.getX() + (-dz / len) * side * 4.0, mob.getY(), mob.getZ() + (dx / len) * side * 4.0, moveSpeed * 0.9, tickCounter, false);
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

        // Garrisons patrol close to their outpost exterior perimeter ring (outside inner fortress keepout!)
        if (u.isGarrison) {
            StructureRegistry.StructureEntry op = data.getStructureRegistry().get(u.laneKey);
            if (op != null) {
                double cx = (op.minX() + op.maxX()) * 0.5;
                double cz = (op.minZ() + op.maxZ()) * 0.5;
                double ang = (Math.PI * 2.0 * Math.abs(u.id.hashCode() % 12)) / 12.0;
                double[] rp = computeGarrisonRingPos(op, cx, cz, ang);
                if (mob.distanceToSqr(rp[0], mob.getY(), rp[1]) > 16.0) {
                    moveMobThrottled(ow, mob, u, rp[0], op.originY() + 1.0, rp[1], moveSpeed, tickCounter, false);
                } else {
                    mob.getNavigation().stop();
                }
            }
            return;
        }

        // Advance along cached road-graph tactical polyline with 2-column formation offset
        Vec3 goal = resolveObjectivePos(data, u);
        if (goal == null) return;
        List<double[]> route = getOrBuildSquadRoute(ow, data, u, goal);
        if (route.isEmpty()) {
            double directD2 = mob.distanceToSqr(goal.x, mob.getY(), goal.z);
            if (directD2 <= 4.0 * 4.0 || directD2 > 20.0 * 20.0) {
                mob.getNavigation().stop();
                return;
            }
            moveMobThrottled(ow, mob, u, goal.x, goal.y, goal.z, moveSpeed, tickCounter, false);
            return;
        }
        int wpIdx = Math.min(Math.max(0, UNIT_WP_IDX.getOrDefault(u.id, 0)), Math.max(0, route.size() - 1));
        boolean advanced = false;
        while (wpIdx < route.size() - 1) {
            double[] wp = route.get(wpIdx);
            if (Math.hypot(wp[0] - mob.getX(), wp[2] - mob.getZ()) <= 3.5) {
                wpIdx++;
                advanced = true;
            } else {
                break;
            }
        }
        UNIT_WP_IDX.put(u.id, wpIdx);
        double[] wp = route.get(wpIdx);
        double distGoal = Math.hypot(wp[0] - mob.getX(), wp[2] - mob.getZ());
        if (wpIdx >= Math.max(0, route.size() - 1) && distGoal <= 4.0) {
            mob.getNavigation().stop();
            return;
        }
        // Lateral 2-column offset (+/-1.5m) relative to segment tangent
        double tx = wp[0];
        double ty = wp[1];
        double tz = wp[2];
        double[] nextPt = (wpIdx + 1 < route.size()) ? route.get(wpIdx + 1) : wp;
        double sdx = nextPt[0] - mob.getX();
        double sdz = nextPt[2] - mob.getZ();
        double sLen = Math.hypot(sdx, sdz);
        if (sLen > 1.0 && distGoal > 2.5) {
            double side = (u.id.hashCode() & 1) == 0 ? 1.5 : -1.5;
            tx += (-sdz / sLen) * side;
            tz += (sdx / sLen) * side;
        }
        moveMobThrottled(ow, mob, u, tx, ty, tz, moveSpeed, tickCounter, advanced);
    }

    private static void moveMobThrottled(
            ServerLevel ow, Mob mob, WarfrontStore.SquadUnitRecord u,
            double tx, double ty, double tz, double speed, int tickCounter, boolean forceNow
    ) {
        int lastNav = UNIT_LAST_NAV_TICK.getOrDefault(u.id, -999);
        boolean due = tickCounter < lastNav || (tickCounter - lastNav) >= 40;
        if (due) {
            if (mob instanceof PathfinderMob pm) {
                String reservedId = NEXT_NAV_UNIT_BY_PARITY[currentSliceParity];
                boolean isReserved = reservedId != null && reservedId.equals(u.id);
                boolean slotOpen = navCallsThisTick < 1 && (reservedId == null || reservedId.isEmpty() || isReserved);
                if (slotOpen) {
                    navCallsThisTick++;
                    if (isReserved) NEXT_NAV_UNIT_BY_PARITY[currentSliceParity] = "";
                    UNIT_LAST_NAV_TICK.put(u.id, tickCounter);
                    if (!pm.getNavigation().moveTo(tx, ty, tz, 1.15)) {
                        pm.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
                    }
                } else {
                    if (lastNav < BEST_DEF_TICK_BY_PARITY[currentSliceParity]) {
                        BEST_DEF_TICK_BY_PARITY[currentSliceParity] = lastNav;
                        BEST_DEF_ID_BY_PARITY[currentSliceParity] = u.id;
                    }
                    if (pm.getNavigation().isDone()) {
                        pm.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
                    }
                }
            } else {
                UNIT_LAST_NAV_TICK.put(u.id, tickCounter);
                mob.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
            }
        } else if (forceNow && mob instanceof PathfinderMob pm && pm.getNavigation().isDone()) {
            pm.getMoveControl().setWantedPosition(tx, ty, tz, 1.0);
        }
        // 24-tick anti-stuck nudge verified against clear headroom support Y
        double[] lastPos = UNIT_LAST_POS.get(u.id);
        if (lastPos == null || Math.hypot(mob.getX() - lastPos[0], mob.getZ() - lastPos[1]) > 0.65) {
            UNIT_LAST_POS.put(u.id, new double[]{mob.getX(), mob.getZ()});
            UNIT_STUCK_SINCE_TICK.put(u.id, tickCounter);
        } else {
            int stuckSince = UNIT_STUCK_SINCE_TICK.getOrDefault(u.id, tickCounter);
            if (tickCounter - stuckSince >= 24) {
                double dx = tx - mob.getX();
                double dz = tz - mob.getZ();
                double len = Math.hypot(dx, dz);
                if (len > 0.5) {
                    double nx = mob.getX() + (dx / len) * 0.45;
                    double nz = mob.getZ() + (dz / len) * 0.45;
                    double ny = SupplyConvoyManager.scanColumnSupportY(ow, Mth.floor(nx), Mth.floor(nz), mob.getY());
                    if (Double.isFinite(ny) && Math.abs(ny - mob.getY()) <= 1.5) {
                        mob.setPos(nx, ny, nz);
                    }
                }
                UNIT_STUCK_SINCE_TICK.put(u.id, tickCounter);
            }
        }
    }

    private static double[] pushOutsideOutpostKeepout(StructureRegistry.StructureEntry op, double x, double z, double margin) {
        if (op == null) return new double[]{x, z};
        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(op);
        double minX = keep[0] - margin;
        double maxX = keep[2] + margin;
        double minZ = keep[1] - margin;
        double maxZ = keep[3] + margin;
        if (x < minX || x > maxX || z < minZ || z > maxZ) {
            return new double[]{x, z};
        }
        double cx = 0.5 * (keep[0] + keep[2]);
        double cz = 0.5 * (keep[1] + keep[3]);
        double dx = x - cx;
        double dz = z - cz;
        double len = Math.hypot(dx, dz);
        if (len < 1e-4) {
            dx = 1.0;
            dz = 0.0;
            len = 1.0;
        }
        double ux = dx / len;
        double uz = dz / len;
        double hx = 0.5 * (maxX - minX);
        double hz = 0.5 * (maxZ - minZ);
        double tx = Math.abs(ux) > 1e-4 ? hx / Math.abs(ux) : Double.MAX_VALUE;
        double tz = Math.abs(uz) > 1e-4 ? hz / Math.abs(uz) : Double.MAX_VALUE;
        double exit = Math.min(tx, tz) + 0.5;
        return new double[]{cx + ux * exit, cz + uz * exit};
    }

    private static double[] computeGarrisonRingPos(StructureRegistry.StructureEntry op, double cx, double cz, double ang) {
        double cos = Math.cos(ang);
        double sin = Math.sin(ang);
        double r = 14.0;
        if (op != null) {
            int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(op);
            double hx = 0.5 * (keep[2] - keep[0]) + 2.5;
            double hz = 0.5 * (keep[3] - keep[1]) + 2.5;
            double tx = Math.abs(cos) > 1e-4 ? hx / Math.abs(cos) : Double.MAX_VALUE;
            double tz = Math.abs(sin) > 1e-4 ? hz / Math.abs(sin) : Double.MAX_VALUE;
            r = Math.max(14.0, Math.min(tx, tz));
        }
        return new double[]{cx + cos * r, cz + sin * r};
    }

    private static List<double[]> getOrBuildSquadRoute(ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u, Vec3 goal) {
        SupplyConvoyManager.RoadGraphSnapshot snap = SupplyConvoyManager.getAvailableOrScheduleAsyncRoadGraphSnapshot(data);
        String key = u.targetOutpostId + ":" + Mth.floor(goal.x / 8.0) + "," + Mth.floor(goal.z / 8.0);
        CachedRoute cr = SQUAD_ROUTE_CACHE.get(u.squadId);
        if (snap == null || snap.rev() < 0) {
            if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key)) {
                syncUnitRouteGen(u.id, cr.generation());
                return cr.waypoints();
            }
            return List.of();
        }
        int readyRev = snap.rev();
        if (cr != null && cr.targetKey().equals(key) && cr.roadRev() == readyRev && !cr.waypoints().isEmpty()) {
            syncUnitRouteGen(u.id, cr.generation());
            return cr.waypoints();
        }
        long nowMs = System.currentTimeMillis();
        String memoKey = Mth.floor(u.x / 24.0) + "," + Mth.floor(u.z / 24.0) + "->" + key;
        CachedRoute memo = ROUTE_MEMO_CACHE.get(memoKey);
        if (memo != null && memo.roadRev() == readyRev && nowMs < memo.expiresAtMs()) {
            if (memo.waypoints().isEmpty()) {
                return List.of();
            }
            SQUAD_ROUTE_CACHE.put(u.squadId, memo);
            syncUnitRouteGen(u.id, memo.generation());
            return memo.waypoints();
        }
        scheduleAsyncRoute(data, snap, memoKey, key, u.x, u.y, u.z, goal.x, goal.y, goal.z);
        if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key) && cr.roadRev() == readyRev) {
            syncUnitRouteGen(u.id, cr.generation());
            return cr.waypoints();
        }
        return List.of();
    }

    private static List<double[]> getOrBuildUnitRoute(ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u, Vec3 goal) {
        SupplyConvoyManager.RoadGraphSnapshot snap = SupplyConvoyManager.getAvailableOrScheduleAsyncRoadGraphSnapshot(data);
        String key = u.targetOutpostId + ":" + Mth.floor(goal.x / 8.0) + "," + Mth.floor(goal.z / 8.0);
        CachedRoute cr = UNIT_ROUTE_CACHE.get(u.id);
        if (snap == null || snap.rev() < 0) {
            if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key)) {
                syncUnitRouteGen(u.id, cr.generation());
                return cr.waypoints();
            }
            return List.of();
        }
        int readyRev = snap.rev();
        if (cr != null && cr.targetKey().equals(key) && cr.roadRev() == readyRev && !cr.waypoints().isEmpty()) {
            syncUnitRouteGen(u.id, cr.generation());
            return cr.waypoints();
        }
        long nowMs = System.currentTimeMillis();
        String memoKey = Mth.floor(u.x / 24.0) + "," + Mth.floor(u.z / 24.0) + "->" + key;
        CachedRoute memo = ROUTE_MEMO_CACHE.get(memoKey);
        if (memo != null && memo.roadRev() == readyRev && nowMs < memo.expiresAtMs()) {
            if (memo.waypoints().isEmpty()) {
                return List.of();
            }
            UNIT_ROUTE_CACHE.put(u.id, memo);
            syncUnitRouteGen(u.id, memo.generation());
            return memo.waypoints();
        }
        scheduleAsyncRoute(data, snap, memoKey, key, u.x, u.y, u.z, goal.x, goal.y, goal.z);
        if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key) && cr.roadRev() == readyRev) {
            syncUnitRouteGen(u.id, cr.generation());
            return cr.waypoints();
        }
        return List.of();
    }

    private static void scheduleAsyncRoute(
            CampaignSavedData data,
            SupplyConvoyManager.RoadGraphSnapshot snap,
            String memoKey,
            String targetKey,
            double ux, double uy, double uz,
            double gx, double gy, double gz
    ) {
        if (snap == null) return;
        final int readyRev = snap.rev();
        final com.starfall.bastion.logistics.ConvoyRoadGraph readyGraph = snap.graph();
        final StructureRegistry finalRegSnap = snap.regSnap();
        if (finalRegSnap == null || readyGraph == null) return;

        final int epoch;
        synchronized (ROUTE_CACHE_LOCK) {
            if (IN_FLIGHT_MEMO_KEYS.containsKey(memoKey)) return;
            epoch = routeEpoch;
            IN_FLIGHT_MEMO_KEYS.put(memoKey, epoch);
        }
        try {
            final com.starfall.bastion.logistics.LogisticsConfig logCfg = StarfallConfig.get().logistics();
            routePlansThisTick++;
            ASYNC_ROUTE_EXEC.execute(() -> {
                try {
                    List<double[]> wps = SupplyConvoyManager.planGroundTacticalRouteOnSnapshot(
                            finalRegSnap, readyGraph, logCfg, ux, uy, uz, gx, gy, gz
                    );
                    synchronized (ROUTE_CACHE_LOCK) {
                        if (routeEpoch == epoch) {
                            long exp = wps.isEmpty() ? (System.currentTimeMillis() + 10_000L) : Long.MAX_VALUE;
                            ROUTE_MEMO_CACHE.put(memoKey, new CachedRoute(NEXT_ROUTE_GEN.getAndIncrement(), targetKey, readyRev, wps, exp));
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.warn("[StarfallWarfrontAI] Async route plan failed ({}): {}", memoKey, t.toString());
                } finally {
                    synchronized (ROUTE_CACHE_LOCK) {
                        Integer ownerEpoch = IN_FLIGHT_MEMO_KEYS.get(memoKey);
                        if (ownerEpoch != null && ownerEpoch == epoch) {
                            IN_FLIGHT_MEMO_KEYS.remove(memoKey);
                        }
                    }
                }
            });
        } catch (Throwable t) {
            synchronized (ROUTE_CACHE_LOCK) {
                Integer ownerEpoch = IN_FLIGHT_MEMO_KEYS.get(memoKey);
                if (ownerEpoch != null && ownerEpoch == epoch) {
                    IN_FLIGHT_MEMO_KEYS.remove(memoKey);
                }
            }
            LOGGER.warn("[StarfallWarfrontAI] Failed scheduling async route ({}): {}", memoKey, t.toString());
        }
    }

    private static void syncUnitRouteGen(String unitId, int gen) {
        Integer prev = UNIT_ROUTE_GEN.put(unitId, gen);
        if (prev == null || prev != gen) {
            UNIT_WP_IDX.put(unitId, 0);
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
        if (cachedUuid == null && (tickCounter - lastTick) < 12 && tickCounter >= lastTick) {
            return null;
        }
        if (targetScansThisTick >= 2) {
            if (cachedUuid != null) {
                Entity c = findEntity(ow, cachedUuid);
                if (c != null && c.isAlive() && c.distanceToSqr(mob) <= range * range && isValidOpponent(c, friendly)) {
                    return c;
                }
            }
            return null;
        }
        targetScansThisTick++;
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

    private static void refreshCachedHoldOutpostGoal(CampaignSavedData data) {
        StructureRegistry reg = data.getStructureRegistry();
        WarfrontStore ws = data.getWarfrontStore();
        SiteAnchor hq = data.getHqAnchor();
        int hqX = hq != null ? hq.x() : 0;
        int hqZ = hq != null ? hq.z() : 0;
        if (hq != null) {
            double[] safeHq = SupplyConvoyManager.resolveSafeHqRoadStaging(
                    data, reg.findBySlot("command_hub"), hq.x() + 10.5, hq.y() + 1.0, hq.z() + 10.5, false
            );
            cachedSafeHqRallyGoal = new Vec3(safeHq[0], safeHq[1], safeHq[2]);
        }
        var adj = OutpostContestAndContractService.getCachedAdjacency(data);
        var pair = WarfrontDirectorLogic.pickActiveFrontlinePair(adj, reg, ws, hqX, hqZ);
        if (pair.friendlyOutpostId().isEmpty()) {
            cachedHoldOutpostGoal = null;
            return;
        }
        StructureRegistry.StructureEntry fOp = reg.get(pair.friendlyOutpostId());
        StructureRegistry.StructureEntry eOp = !pair.enemyOutpostId().isEmpty() ? reg.get(pair.enemyOutpostId()) : null;
        if (fOp == null) {
            cachedHoldOutpostGoal = null;
            return;
        }
        double fcx = (fOp.minX() + fOp.maxX()) * 0.5;
        double fcz = (fOp.minZ() + fOp.maxZ()) * 0.5;
        if (eOp != null) {
            boolean enemyContesting = false;
            for (WarfrontStore.SquadUnitRecord eu : ws.allUnits()) {
                if (eu.alive && eu.faction == WarfrontStore.Faction.ENEMY
                        && Math.hypot(eu.x - fcx, eu.z - fcz) <= 36.0) {
                    enemyContesting = true;
                    break;
                }
            }
            if (!enemyContesting) {
                double ecx = (eOp.minX() + eOp.maxX()) * 0.5;
                double ecz = (eOp.minZ() + eOp.maxZ()) * 0.5;
                cachedHoldOutpostGoal = new Vec3(fcx + (ecx - fcx) * 0.35, fOp.originY() + 1.0, fcz + (ecz - fcz) * 0.35);
                return;
            }
        }
        double[] ext = resolveOutpostExteriorPoint(data, fOp, hqX, hqZ, 13.0);
        cachedHoldOutpostGoal = new Vec3(ext[0], ext[1], ext[2]);
    }

    private static Vec3 resolveObjectivePos(CampaignSavedData data, WarfrontStore.SquadUnitRecord u) {
        if (u.isContractTarget) {
            WarfrontStore.ContractState cs = data.getWarfrontStore().getContract();
            if (cs.active) {
                return new Vec3(cs.targetX + 0.5, cs.targetY + 1.0, cs.targetZ + 0.5);
            }
            return new Vec3(u.x, u.y, u.z);
        }
        StructureRegistry reg = data.getStructureRegistry();
        WarfrontStore ws = data.getWarfrontStore();
        SiteAnchor hq = data.getHqAnchor();
        int hqX = hq != null ? hq.x() : 0;
        int hqZ = hq != null ? hq.z() : 0;

        // Friendly HOLD_OUTPOSTS pushes toward the cached active frontline clash point along the highway
        if (u.faction == WarfrontStore.Faction.FRIENDLY && ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS && !u.isSpearhead) {
            if (cachedHoldOutpostGoal != null) return cachedHoldOutpostGoal;
        }

        if (u.targetOutpostId != null && !u.targetOutpostId.isBlank() && !"hq".equals(u.targetOutpostId)) {
            StructureRegistry.StructureEntry op = reg.get(u.targetOutpostId);
            if (op != null) {
                double[] ext = resolveOutpostExteriorPoint(data, op, hqX, hqZ, 13.0);
                return new Vec3(ext[0], ext[1], ext[2]);
            }
        }
        if (cachedSafeHqRallyGoal != null) return cachedSafeHqRallyGoal;
        if (hq == null) return null;
        return new Vec3(hq.x() + 10.5, hq.y() + 1.0, hq.z() + 10.5);
    }

    public static String resolveFriendlyOrderTargetId(CampaignSavedData data, WarfrontStore ws) {
        SiteAnchor hq = data.getHqAnchor();
        return switch (ws.getFriendlyOrder()) {
            case ASSAULT -> ws.getAssaultTargetOutpostId();
            case HOLD_OUTPOSTS -> {
                var adj = OutpostContestAndContractService.getCachedAdjacency(data);
                var pair = WarfrontDirectorLogic.pickActiveFrontlinePair(adj, data.getStructureRegistry(), ws,
                        hq != null ? hq.x() : 0, hq != null ? hq.z() : 0);
                yield !pair.friendlyOutpostId().isEmpty() ? pair.friendlyOutpostId() : "hq";
            }
            case DEFEND_HQ, RALLY -> "hq";
        };
    }

    private static void setAttr(AttributeInstance inst, double val) {
        if (inst != null) inst.setBaseValue(val);
    }
}
