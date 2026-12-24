package com.starfall.bastion.warfront;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.BaseMerchantService;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.companion.CompanionConfig;
import com.starfall.bastion.companion.CompanionTacticsLogic;
import com.starfall.bastion.companion.NpcCombatNormalizer;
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
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import org.joml.Vector3f;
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
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.HitResult;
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
    public static final String TAG_WF_SEAT_PREFIX = "starfall_wf_seat_";
    public static final String TAG_HOSTILE = "starfall_hostile";
    public static final String TAG_ENEMY = "starfall_enemy";
    public static final String TAG_ENEMY_VEHICLE = "starfall_enemy_vehicle";
    private static final int MAX_NAV_CALLS_PER_TICK = 6;
    private static final int MAX_TARGET_SCANS_PER_TICK = 8;
    private static final int MAX_FRIENDLY_SHUTTLES = 5;
    private static final int MAX_ENEMY_SHUTTLES = 6;
    private static final double SHUTTLE_DISMOUNT_DIST = 10.0;
    private static final double SHUTTLE_COMBAT_DISMOUNT_DIST = 22.0;
    private static final double SHUTTLE_DROP_PROXIMITY_FOR_COMBAT = 28.0;
    private static final int SHUTTLE_RETURN_MAX_TICKS = 4800;
    private static final int SHUTTLE_OUTBOUND_MAX_TICKS = 9600;
    private static final long SHUTTLE_STALL_THRESHOLD_TICKS = 400L;
    private static final double SHUTTLE_PHYSICAL_SPEED = 0.45;
    private static final double SHUTTLE_VIRTUAL_SPEED = 0.48;
    private static final double SPEARHEAD_PHYSICAL_SPEED = 0.34;
    private static final double SPEARHEAD_VIRTUAL_SPEED = 0.34;
    private static final double MAX_LATERAL_STEP_PER_TICK = 0.08;
    private static final double NON_LOS_PURSUIT_RANGE = 20.0;
    private static final double OUTPOST_RING_MIN_R = 18.5;
    private static final double OUTPOST_RING_MAX_R = 21.5;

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
    private static final Map<String, Long> SQUAD_FOCUS_TICK = new HashMap<>();
    private static final Map<String, String> UNIT_FOCUS_TARGET = new ConcurrentHashMap<>();
    private static final Map<String, Long> UNIT_EMPTY_SCAN_TICK = new ConcurrentHashMap<>();
    private static final Map<String, Vec3> ENEMY_SHUTTLE_RETREAT_GOAL = new ConcurrentHashMap<>();
    private static final Map<String, Long> ENEMY_SHUTTLE_RETREAT_EVAL_TICK = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_LAST_MAT_TICK = new HashMap<>();
    private static final Map<UUID, String> VEHICLE_UUID_TO_UNIT = new ConcurrentHashMap<>();
    private static final Map<String, Long> VEHICLE_LAST_STEP_TICK = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_VEHICLE_BASE_TICK = new ConcurrentHashMap<>();
    private static final Map<String, Double> VEHICLE_SPEED_MAP = new ConcurrentHashMap<>();
    private static final Map<String, Double> VEHICLE_LATERAL_OFFSET = new ConcurrentHashMap<>();
    private static final Set<String> VEHICLE_YIELDING_IDS = ConcurrentHashMap.newKeySet();
    private static final Map<String, CachedRoute> SQUAD_ROUTE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CachedRoute> UNIT_ROUTE_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CachedRoute> ROUTE_MEMO_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_WP_IDX = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_ROUTE_GEN = new ConcurrentHashMap<>();
    private static final Map<String, Integer> UNIT_LAST_NAV_TICK = new HashMap<>();
    private static final Map<String, double[]> UNIT_LAST_POS = new HashMap<>();
    private static final Map<String, Long> UNIT_STUCK_SINCE_TICK = new HashMap<>();
    private static final Map<String, Integer> UNIT_NO_LOS_PURSUIT_TICKS = new ConcurrentHashMap<>();
    private static final Map<String, Map<String, Long>> UNIT_IGNORED_TARGETS = new ConcurrentHashMap<>();
    private static long activeWarfrontTicks = 0L;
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
        UNIT_FOCUS_TARGET.clear();
        UNIT_EMPTY_SCAN_TICK.clear();
        ENEMY_SHUTTLE_RETREAT_GOAL.clear();
        ENEMY_SHUTTLE_RETREAT_EVAL_TICK.clear();
        UNIT_LAST_MAT_TICK.clear();
        VEHICLE_UUID_TO_UNIT.clear();
        VEHICLE_LAST_STEP_TICK.clear();
        LAST_VEHICLE_BASE_TICK.clear();
        VEHICLE_SPEED_MAP.clear();
        VEHICLE_LATERAL_OFFSET.clear();
        VEHICLE_YIELDING_IDS.clear();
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
        UNIT_NO_LOS_PURSUIT_TICKS.clear();
        UNIT_IGNORED_TARGETS.clear();
        activeWarfrontTicks = 0L;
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

    public static double getGroundVehicleSpeed(String unitId) {
        return unitId == null ? 0.0 : VEHICLE_SPEED_MAP.getOrDefault(unitId, 0.0);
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
     * Open-sky heightmap ground lookup for aerial/contract/Blood Moon exterior spawns ONLY.
     */
    public static double resolveGroundYFromSky(ServerLevel ow, int x, int z, int fallbackY) {
        if (ow == null) return Math.max(48, fallbackY);
        BlockPos p = new BlockPos(x, Math.max(48, fallbackY), z);
        if (ow.areEntitiesLoaded(ChunkPos.asLong(p))) {
            int h = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            if (h >= 48) return h;
        }
        return Math.max(48, fallbackY);
    }

    static double scanLocalWalkableColumnY(ServerLevel ow, int x, int z, int refY, int upSpan, int downSpan) {
        if (ow == null) return Double.NaN;
        if (!ow.areEntitiesLoaded(ChunkPos.asLong(x >> 4, z >> 4))) return Double.NaN;
        int minY = Math.max(48, refY - downSpan);
        int maxY = Math.min(ow.getMaxBuildHeight() - 3, refY + upSpan);
        // Prefer walkable floors closest to refY (0, -1, +1, -2, ...) so low roofs/arches at +2/+3 never win over the floor
        int[] dyOrder = {0, -1, 1, -2, 2, -3, -4, -5, -6, 3};
        for (int dy : dyOrder) {
            int y = refY + dy;
            if (y < minY || y > maxY) continue;
            BlockPos bp = new BlockPos(x, y, z);
            var bs = ow.getBlockState(bp);
            if (bs.isAir() || !bs.getFluidState().isEmpty()) continue;
            if (com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(bs)
                    && !com.starfall.bastion.defense.MffsAllyFilter.isEnemyCitadelField(bp)) continue;
            var shape = bs.getCollisionShape(ow, bp);
            if (shape.isEmpty()) continue;
            double top = y + shape.max(net.minecraft.core.Direction.Axis.Y);
            if (hasWalkableHeadroom(ow, x, y + 1, z)) {
                return top;
            }
        }
        return Double.NaN;
    }

    static boolean hasWalkableHeadroom(ServerLevel ow, int x, int startY, int z) {
        for (int dy = 0; dy <= 1; dy++) {
            BlockPos cp = new BlockPos(x, startY + dy, z);
            var cs = ow.getBlockState(cp);
            if (!cs.getFluidState().isEmpty()) return false;
            if (cs.isAir() || cs.canBeReplaced()) continue;
            if (com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(cs)
                    && !com.starfall.bastion.defense.MffsAllyFilter.isEnemyCitadelField(cp)) continue;
            var shape = cs.getCollisionShape(ow, cp);
            if (!shape.isEmpty() && shape.max(net.minecraft.core.Direction.Axis.Y) > 0.25) {
                return false;
            }
        }
        return true;
    }

    static double[] clampOffsetToWalkableFloor(
            ServerLevel ow, double baseX, double baseY, double baseZ, double offX, double offZ
    ) {
        if (ow == null) {
            return new double[]{baseX + offX, baseY, baseZ + offZ};
        }
        double targetX = baseX + offX;
        double targetZ = baseZ + offZ;
        if (!ow.areEntitiesLoaded(ChunkPos.asLong(Mth.floor(targetX) >> 4, Mth.floor(targetZ) >> 4))) {
            return new double[]{targetX, baseY, targetZ};
        }
        int refY = Mth.floor(baseY);
        double[] scales = {1.0, 0.5, 0.0};
        for (double s : scales) {
            double cx = baseX + offX * s;
            double cz = baseZ + offZ * s;
            double ly = scanLocalWalkableColumnY(ow, Mth.floor(cx), Mth.floor(cz), refY, 3, 5);
            if (!Double.isNaN(ly)) {
                return new double[]{cx, ly, cz};
            }
        }
        return new double[]{baseX, resolveWalkableGroundY(ow, Mth.floor(baseX), Mth.floor(baseZ), refY), baseZ};
    }

    /**
     * Headroom-safe walkable ground Y lookup that avoids snapping infantry onto HQ roofs, gate arches,
     * or mountain peaks sealing a highway tunnel.
     */
    public static double resolveWalkableGroundY(ServerLevel ow, int x, int z, int refY) {
        if (ow == null) return Math.max(48, refY);
        BlockPos p = new BlockPos(x, Math.max(48, refY), z);
        if (ow.areEntitiesLoaded(ChunkPos.asLong(p))) {
            double local = scanLocalWalkableColumnY(ow, x, z, refY, 3, 6);
            if (!Double.isNaN(local)) {
                return local;
            }
            int h = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            // Tunnel / roof guard: NEVER jump up onto a mountain peak or sealed roof above refY!
            if (h > refY + 6) {
                return Math.max(48, refY);
            }
            if (h >= 48 && Math.abs(h - refY) <= 6) {
                boolean dryBelow = ow.getBlockState(new BlockPos(x, h - 1, z)).getFluidState().isEmpty();
                boolean dryAt = ow.getBlockState(new BlockPos(x, h, z)).getFluidState().isEmpty();
                if (dryBelow && dryAt) {
                    return h;
                }
            }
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
        // Strictly outside r=17m circular fortress wall and strictly inside contestRadius=24.0m
        double targetR = Math.max(OUTPOST_RING_MIN_R, Math.min(OUTPOST_RING_MAX_R, standOffMeters));
        return new double[]{cx + ux * targetR, cy, cz + uz * targetR};
    }

    /**
     * Pure-Java lookahead waypoint advancement that avoids carrotIdx corner-cut starvation.
     * Checks k in [currentWpIdx .. min(size-1, currentWpIdx+2)] and advances past the furthest reached
     * or segment-passed waypoint within the local window.
     */
    public static int advanceWaypointIndexLookahead(
            List<double[]> route,
            int currentWpIdx,
            double x,
            double z,
            double reachDist
    ) {
        return WarfrontDirectorLogic.advanceWaypointIndexLookahead(route, currentWpIdx, x, z, reachDist);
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

            double[] safePos = clampOffsetToWalkableFloor(ow, ox, oy, oz, ((i % 2) - 0.5) * 2.5, ((i / 2) - 0.5) * 2.5);
            double fx = safePos[0];
            double fy = safePos[1];
            double fz = safePos[2];

            WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId("fu"));
            u.faction = WarfrontStore.Faction.FRIENDLY;
            u.squadId = squadId;
            u.roleId = rDef.roleId();
            u.entityType = "easy_npc:humanoid";
            u.x = fx; u.y = fy; u.z = fz;
            u.slotIndex = i & 3;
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
        if (ws.countAliveSpearheadVehicles(WarfrontStore.Faction.FRIENDLY) >= cfg.maxActiveFriendlySpearheadVehicles()) {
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
        return spawnEnemySquad(ow, data, roles, ox, oy, oz, targetOutpostId, laneKey, isBloodMoon, isContractTarget, isGarrison, true);
    }

    public static int spawnEnemySquad(
            ServerLevel ow, CampaignSavedData data, List<String> roles,
            double ox, double oy, double oz, String targetOutpostId, String laneKey,
            boolean isBloodMoon, boolean isContractTarget, boolean isGarrison, boolean allowMaterialize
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
            double ey;
            double ez = oz;
            if (isGarrison) {
                double ang = (Math.PI * 2.0 * i) / Math.max(1, roles.size());
                StructureRegistry.StructureEntry op = data.getStructureRegistry().get(laneKey);
                double[] rp = computeGarrisonRingPos(op, ox, oz, ang);
                ex = rp[0];
                ez = rp[1];
                ey = resolveWalkableGroundY(ow, (int) Math.floor(ex), (int) Math.floor(ez), (int) Math.floor(oy));
            } else {
                double offX = ((i % 2) - 0.5) * 3.0;
                double offZ = ((i / 2) - 0.5) * 3.0;
                double[] safePos = clampOffsetToWalkableFloor(ow, ox, oy, oz, offX, offZ);
                ex = safePos[0];
                ey = safePos[1];
                ez = safePos[2];
                StructureRegistry.StructureEntry opKeep = (laneKey != null && !laneKey.isEmpty()) ? data.getStructureRegistry().get(laneKey) : null;
                if (opKeep != null && (opKeep.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                        || opKeep.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY)) {
                    double[] pushed = pushOutsideOutpostKeepout(opKeep, ex, ez, 2.0);
                    ex = pushed[0];
                    ez = pushed[1];
                    ey = resolveWalkableGroundY(ow, (int) Math.floor(ex), (int) Math.floor(ez), (int) Math.floor(ey));
                }
            }
            double maxHp = rDef.maxHp() * hpMult * (isContractTarget && i == 0 ? 1.8 : 1.0);

            WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId(isGarrison ? "eg" : "eu"));
            u.faction = WarfrontStore.Faction.ENEMY;
            u.squadId = squadId;
            u.roleId = rDef.roleId();
            u.entityType = "easy_npc:humanoid";
            u.x = ex; u.y = ey; u.z = ez;
            u.slotIndex = i & 3;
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
            Entity ent = allowMaterialize
                    ? materializeInfantry(ow, data, u, label, maxHp, rDef.armor(), rDef.moveSpeed(), rDef.gunId(), false)
                    : null;
            u.virtualized = (ent == null);
            if (!allowMaterialize) {
                u.entityUuid = "";
            }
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
        if (!isContract && ws.countAliveSpearheadVehicles(WarfrontStore.Faction.ENEMY) >= cfg.maxActiveEnemyVehicles()) {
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

        boolean allowMatNow = true;
        if (!isContract && !isBloodMoon && ow != null && ow.getServer() != null) {
            int simDist = ow.getServer().getPlayerList().getSimulationDistance();
            double effMatR = Math.max(80.0, Math.min(cfg.materializeRadius(), Math.max(1, simDist - 1) * 16.0));
            boolean hasAnyAlivePlayer = false;
            boolean playerInMatRange = false;
            for (ServerPlayer sp : ow.getServer().getPlayerList().getPlayers()) {
                if (!isOverworldObserver(sp, ow)) continue;
                hasAnyAlivePlayer = true;
                if (Math.hypot(sp.getX() - x, sp.getZ() - z) <= effMatR) {
                    playerInMatRange = true;
                    break;
                }
            }
            if (hasAnyAlivePlayer && !playerInMatRange) {
                allowMatNow = false;
            }
        }

        Entity veh = allowMatNow ? materializeVehicle(ow, u, false) : null;
        u.virtualized = (veh == null);
        if (!allowMatNow) u.entityUuid = "";
        ws.putUnit(u);
        data.setDirty();
        return u.id;
    }

    private static Entity materializeInfantry(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u,
            String label, double maxHp, double armor, double speed, String gunId, boolean friendly
    ) {
        BlockPos bp = BlockPos.containing(u.x, u.y, u.z);
        if (!ow.areEntitiesLoaded(ChunkPos.asLong(bp))) return null;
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
            NpcCombatNormalizer.applyCombatSoldier(mob);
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
        if (!ow.areEntitiesLoaded(ChunkPos.asLong(bp))) return null;
        if (u.isNaval) {
            u.y = 63.0;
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
            float realMax = Math.max(20.0f, ve.getMaxHealth());
            float ratio = u.maxHp > 0.0f ? Mth.clamp(u.hp / u.maxHp, 0.05f, 1.0f) : 1.0f;
            u.maxHp = realMax;
            u.hp = Math.max(1.0f, realMax * ratio);
            ve.setHealth(u.hp);
        }
        try {
            if (!ow.addFreshEntity(veh)) return null;
        } finally {
            veh.removeTag(TAG_WF_SPAWNING);
        }
        u.entityUuid = veh.getUUID().toString();
        VEHICLE_UUID_TO_UNIT.put(veh.getUUID(), u.id);
        if (!u.isAirborne && !u.isNaval) {
            attachImmortalVehicleDriver(ow, veh, u, friendly);
        }
        if (u.isShuttleApc) {
            updateShuttleDisplayName(CampaignSavedData.get(ow).getWarfrontStore(), veh, u);
        }
        return veh;
    }

    private static void attachImmortalVehicleDriver(ServerLevel ow, Entity veh, WarfrontStore.SquadUnitRecord u, boolean friendly) {
        if (ow == null || veh == null) return;
        for (Entity p : veh.getPassengers()) {
            if (p.getTags().contains(TAG_WF_DRIVER)) return;
        }
        EntityType<?> npcType = BuiltInRegistries.ENTITY_TYPE.get(ResourceLocation.parse("easy_npc:humanoid"));
        if (npcType == EntityType.PIG) npcType = EntityType.VILLAGER;
        Entity drv = npcType.create(ow, null, veh.blockPosition(), MobSpawnType.EVENT, true, false);
        if (drv == null) return;
        drv.moveTo(veh.getX(), veh.getY(), veh.getZ(), u.headingYaw, 0.0f);
        drv.addTag(TAG_WF_DRIVER);
        drv.addTag(TAG_WF_SPAWNING);
        drv.addTag(TAG_WF_ID_PREFIX + u.id);
        if (friendly) {
            drv.addTag(CompanionAiService.TAG_FRIENDLY);
            CompanionAiService.assignAllyTeam(ow, drv);
            drv.setCustomName(Component.literal("§a[駕駛員]"));
        } else {
            drv.addTag(TAG_HOSTILE);
            drv.addTag(TAG_ENEMY);
            assignEnemyTeam(ow, drv);
            drv.setCustomName(Component.literal("§c[敵軍駕駛員]"));
        }
        drv.setCustomNameVisible(false);
        if (drv instanceof Mob dm) {
            dm.setPersistenceRequired();
            dm.setNoAi(true);
            NpcCombatNormalizer.applyImmortalService(dm);
        }
        try {
            if (ow.addFreshEntity(drv)) {
                drv.startRiding(veh, true);
            }
        } finally {
            drv.removeTag(TAG_WF_SPAWNING);
        }
    }

    public static double[] computeFormationOffsetXZ(int slotIndex, double tangentX, double tangentZ) {
        double len = Math.hypot(tangentX, tangentZ);
        double tx = len > 1e-4 ? tangentX / len : 0.0;
        double tz = len > 1e-4 ? tangentZ / len : 1.0;
        double nx = -tz;
        double nz = tx;
        int s = Math.floorMod(slotIndex, 4);
        double lateral = (s % 2 == 0) ? 1.8 : -1.8;
        double rowBack = -(s / 2) * 2.6;
        return new double[]{tx * rowBack + nx * lateral, tz * rowBack + nz * lateral};
    }

    public static boolean isMountedInIntactShuttle(Entity e) {
        if (e == null || !(e.level() instanceof ServerLevel ow)) return false;
        Entity veh = e.getVehicle();
        if (veh == null || !veh.isAlive() || !isWarfrontEntity(veh)) return false;
        if (veh instanceof VehicleEntity ve && ve.isWreck()) return false;
        String uid = extractUnitId(e);
        if (uid == null) return false;
        WarfrontStore.SquadUnitRecord rec = CampaignSavedData.get(ow).getWarfrontStore().getUnit(uid);
        return rec != null && rec.alive && rec.ridingVehicleId != null && !rec.ridingVehicleId.isBlank();
    }

    public static String pickFriendlyShuttleEntityId(int barracksTier) {
        String[] prefs = barracksTier >= 4
                ? new String[]{"superbwarfare:lav_150", "fcp:stryker_m2", "fcp:hmmwv_armored_m2"}
                : (barracksTier >= 3
                ? new String[]{"fcp:stryker_m2", "superbwarfare:lav_150", "fcp:hmmwv_armored_m2"}
                : new String[]{"fcp:fmtv", "fcp:hmmwv_cargo", "fcp:hmmwv_armored_m2", "superbwarfare:lav_150", "fcp:hmmwv_soft_top_no_doors"});
        for (String id : prefs) {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            if (rl != null && BuiltInRegistries.ENTITY_TYPE.containsKey(rl)) return id;
        }
        return "superbwarfare:lav_150";
    }

    public static String pickEnemyShuttleEntityId(boolean armored) {
        String[] prefs = armored
                ? new String[]{"fcp:btr80", "fcp:gaz_tigr_mg", "superbwarfare:sodayo_pick_up"}
                : new String[]{"superbwarfare:sodayo_pick_up", "fcp:gaz_tigr_mg", "fcp:btr80"};
        for (String id : prefs) {
            ResourceLocation rl = ResourceLocation.tryParse(id);
            if (rl != null && BuiltInRegistries.ENTITY_TYPE.containsKey(rl)) return id;
        }
        return "superbwarfare:sodayo_pick_up";
    }

    private static int countRidingPassengers(WarfrontStore ws, String vehicleUnitId) {
        if (ws == null || vehicleUnitId == null || vehicleUnitId.isBlank()) return 0;
        int n = 0;
        for (WarfrontStore.SquadUnitRecord r : ws.allUnits()) {
            if (r.alive && vehicleUnitId.equals(r.ridingVehicleId)) n++;
        }
        return n;
    }

    private static void updateShuttleDisplayName(WarfrontStore ws, Entity apcEnt, WarfrontStore.SquadUnitRecord apc) {
        if (apcEnt == null || apc == null || !apc.isShuttleApc) return;
        int pax = countRidingPassengers(ws, apc.id);
        boolean friendly = apc.faction == WarfrontStore.Faction.FRIENDLY;
        String label;
        if (apc.shuttleReturning) {
            label = (friendly ? "§7[返航運兵車 " : "§7[敵返航運兵車 ") + pax + "/4]";
        } else {
            label = (friendly ? "§a[友軍運兵車 " : "§c[敵軍運兵車 ") + pax + "/4]";
        }
        Component cur = apcEnt.getCustomName();
        if (cur == null || !label.equals(cur.getString())) {
            apcEnt.setCustomName(Component.literal(label));
        }
        if (!apcEnt.isCustomNameVisible()) {
            apcEnt.setCustomNameVisible(true);
        }
    }

    /**
     * Mounts up to 4 freshly spawned spearhead escort infantry into the spearhead combat vehicle
     * so they ride into battle instead of trailing on foot.
     */
    public static int mountSpearheadEscortsIntoVehicle(
            ServerLevel ow, CampaignSavedData data, String vehId, String targetOutpostId
    ) {
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord vehRec = ws.getUnit(vehId);
        if (vehRec == null || !vehRec.alive || !vehRec.isVehicle) return 0;
        Entity vehEnt = findEntity(ow, vehRec.entityUuid);
        int maxSeats = 4;
        int mounted = 0;
        for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
            if (mounted >= maxSeats) break;
            if (!u.alive || u.isVehicle || u.faction != WarfrontStore.Faction.FRIENDLY || !u.isSpearhead) continue;
            if (u.ridingVehicleId != null && !u.ridingVehicleId.isBlank()) continue;
            if (targetOutpostId != null && !targetOutpostId.equals(u.targetOutpostId)) continue;
            if (Math.hypot(u.x - vehRec.x, u.z - vehRec.z) > 12.0) continue;
            u.ridingVehicleId = vehRec.id;
            u.slotIndex = mounted;
            u.x = vehRec.x;
            u.y = vehRec.y;
            u.z = vehRec.z;
            Entity pEnt = findEntity(ow, u.entityUuid);
            if (pEnt != null && vehEnt != null) {
                pEnt.addTag(TAG_WF_SEAT_PREFIX + (mounted + 1));
                pEnt.startRiding(vehEnt, true);
            }
            mounted++;
        }
        if (mounted > 0) data.setDirty();
        return mounted;
    }

    public record HighwaySpawnPoint(double x, double y, double z, float headingYaw, String originStopId, boolean offscreenValid) {}

    static boolean isOverworldObserver(ServerPlayer sp, ServerLevel ow) {
        return sp != null && sp.level() == ow && (sp.isSpectator() || sp.isAlive());
    }

    static double computeMinObserverDistSq(ServerLevel ow, List<ServerPlayer> observers, double x, double z) {
        if (observers == null || observers.isEmpty()) return Double.MAX_VALUE;
        double md2 = Double.MAX_VALUE;
        for (ServerPlayer sp : observers) {
            if (!isOverworldObserver(sp, ow)) continue;
            double dx = sp.getX() - x;
            double dz = sp.getZ() - z;
            double d2 = dx * dx + dz * dz;
            if (d2 < md2) md2 = d2;
        }
        return md2;
    }

    private static double minAlivePlayerDistXZ(ServerLevel ow, double x, double z) {
        if (ow == null || ow.getServer() == null) return Double.MAX_VALUE;
        double minD = Double.MAX_VALUE;
        for (ServerPlayer sp : ow.getServer().getPlayerList().getPlayers()) {
            if (!isOverworldObserver(sp, ow)) continue;
            double d = Math.hypot(sp.getX() - x, sp.getZ() - z);
            if (d < minD) minD = d;
        }
        return minD;
    }

    /**
     * Resolves an off-screen (>= 154m from all alive players) highway spawn point behind anchorEnemyOp
     * so enemy reinforcements drive into player sightlines on trucks instead of popping in at the outpost.
     */
    public static HighwaySpawnPoint resolveOffscreenEnemyHighwaySpawn(
            ServerLevel ow, CampaignSavedData data, StructureRegistry.StructureEntry anchorEnemyOp,
            double towardX, double towardZ
    ) {
        double offscreenMinR = 154.0;
        if (anchorEnemyOp == null) {
            return new HighwaySpawnPoint(towardX, 64.0, towardZ, 0.0f, "", false);
        }
        double ecx = (anchorEnemyOp.minX() + anchorEnemyOp.maxX()) * 0.5 + 0.5;
        double ecz = (anchorEnemyOp.minZ() + anchorEnemyOp.maxZ()) * 0.5 + 0.5;
        double anchorPlayerD = minAlivePlayerDistXZ(ow, ecx, ecz);
        if (anchorPlayerD >= offscreenMinR) {
            double[] ext = resolveOutpostExteriorPoint(data, anchorEnemyOp, towardX, towardZ, 19.5);
            if (minAlivePlayerDistXZ(ow, ext[0], ext[2]) >= offscreenMinR) {
                double sy = (ow != null && ow.areEntitiesLoaded(ChunkPos.asLong(Mth.floor(ext[0]) >> 4, Mth.floor(ext[2]) >> 4)))
                        ? resolveWalkableGroundY(ow, Mth.floor(ext[0]), Mth.floor(ext[2]), Mth.floor(ext[1]))
                        : ext[1];
                float yaw = (float) Math.toDegrees(Math.atan2(-(towardX - ext[0]), towardZ - ext[2]));
                return new HighwaySpawnPoint(ext[0], sy, ext[2], yaw, anchorEnemyOp.id(), true);
            }
        }

        // Compute rear direction pointing AWAY from toward/HQ/nearest player into enemy territory
        double rx = ecx - towardX;
        double rz = ecz - towardZ;
        if (Math.hypot(rx, rz) < 8.0) {
            var cit = data.getCitadelAnchor();
            if (cit != null) {
                rx = cit.x() - ecx;
                rz = cit.z() - ecz;
            } else if (data.getHqAnchor() != null) {
                rx = ecx - data.getHqAnchor().x();
                rz = ecz - data.getHqAnchor().z();
            }
        }
        double rLen = Math.hypot(rx, rz);
        if (rLen < 1e-3) {
            rx = 1.0;
            rz = 0.0;
            rLen = 1.0;
        }
        rx /= rLen;
        rz /= rLen;

        StructureRegistry reg = data.getStructureRegistry();
        List<StructureRegistry.StructureEntry> outposts = new ArrayList<>();
        for (StructureRegistry.StructureEntry se : reg.all()) {
            if (se.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || se.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                outposts.add(se);
            }
        }

        HighwaySpawnPoint best = null;
        double bestScore = -Double.MAX_VALUE;
        double[] maxOpDists = {420.0, 900.0, 2000.0};
        for (double maxOpDist : maxOpDists) {
            for (StructureRegistry.StructureEntry r : reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT)) {
                List<int[]> cl = r.roadCenterline();
                if (cl == null || cl.size() < 2) continue;
                int[] first = cl.get(0);
                int[] last = cl.get(cl.size() - 1);
                boolean directIncident = Math.hypot(first[0] + 0.5 - ecx, first[2] + 0.5 - ecz) <= 48.0
                        || Math.hypot(last[0] + 0.5 - ecx, last[2] + 0.5 - ecz) <= 48.0;

                for (int i = 0; i < cl.size(); i += (i + 3 >= cl.size() && i != cl.size() - 1) ? 1 : 3) {
                    int[] pt = cl.get(i);
                    if (pt.length < 3) continue;
                    double px = pt[0] + 0.5;
                    double py = pt[1] + 1.0;
                    double pz = pt[2] + 0.5;
                    if (SupplyConvoyManager.isInsideHqBounds(reg, px, pz)) continue;
                    boolean insideAnyOp = false;
                    for (StructureRegistry.StructureEntry op : outposts) {
                        double ocx = (op.minX() + op.maxX()) * 0.5 + 0.5;
                        double ocz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
                        if (Math.hypot(px - ocx, pz - ocz) < 23.0) {
                            insideAnyOp = true;
                            break;
                        }
                    }
                    if (insideAnyOp) continue;
                    double pDist = minAlivePlayerDistXZ(ow, px, pz);
                    if (pDist < offscreenMinR) continue;
                    double dOp = Math.hypot(px - ecx, pz - ecz);
                    if (dOp < 40.0 || dOp > maxOpDist) continue;
                    double rearDot = ((px - ecx) / dOp) * rx + ((pz - ecz) / dOp) * rz;
                    double score = (directIncident ? 450.0 : 0.0)
                            + rearDot * 240.0
                            - Math.abs(pDist - 178.0) * 0.9
                            - dOp * 0.45;
                    if (score > bestScore) {
                        bestScore = score;
                        double dx = ecx - px;
                        double dz = ecz - pz;
                        if (cl.size() >= 2) {
                            int prevIdx = Math.max(0, i - 1);
                            int nextIdx = Math.min(cl.size() - 1, i + 1);
                            double dPrev = Math.hypot(cl.get(prevIdx)[0] + 0.5 - ecx, cl.get(prevIdx)[2] + 0.5 - ecz);
                            double dNext = Math.hypot(cl.get(nextIdx)[0] + 0.5 - ecx, cl.get(nextIdx)[2] + 0.5 - ecz);
                            int[] towardPt = (dNext <= dPrev) ? cl.get(nextIdx) : cl.get(prevIdx);
                            double tdx = towardPt[0] + 0.5 - px;
                            double tdz = towardPt[2] + 0.5 - pz;
                            if (Math.hypot(tdx, tdz) > 0.25) {
                                dx = tdx;
                                dz = tdz;
                            }
                        }
                        float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                        best = new HighwaySpawnPoint(px, py, pz, yaw, anchorEnemyOp.id(), true);
                    }
                }
            }
            if (best != null) return best;
        }

        // Secondary fallback: another off-screen enemy outpost or Citadel shell
        HighwaySpawnPoint altBest = null;
        double altBestD = Double.MAX_VALUE;
        for (StructureRegistry.StructureEntry se : reg.all()) {
            if (se.id().equals(anchorEnemyOp.id())) continue;
            if (se.kind() != StructureRegistry.StructureKind.OUTPOST_ENEMY
                    && se.kind() != StructureRegistry.StructureKind.CITADEL_SHELL) continue;
            double[] ext;
            if (se.kind() == StructureRegistry.StructureKind.CITADEL_SHELL) {
                double scx = (se.minX() + se.maxX()) * 0.5 + 0.5;
                double scz = (se.minZ() + se.maxZ()) * 0.5 + 0.5;
                double hx = (se.maxX() - se.minX()) * 0.5 + 4.0;
                double hz = (se.maxZ() - se.minZ()) * 0.5 + 4.0;
                double dx = ecx - scx;
                double dz = ecz - scz;
                double len = Math.hypot(dx, dz);
                if (len < 1e-3) {
                    dx = 1.0;
                    dz = 0.0;
                    len = 1.0;
                }
                double ux = dx / len;
                double uz = dz / len;
                double exit = Math.min(
                        Math.abs(ux) > 1e-4 ? hx / Math.abs(ux) : Double.MAX_VALUE,
                        Math.abs(uz) > 1e-4 ? hz / Math.abs(uz) : Double.MAX_VALUE
                ) + 0.5;
                ext = new double[]{scx + ux * exit, se.originY() + 1.0, scz + uz * exit};
            } else {
                ext = resolveOutpostExteriorPoint(data, se, ecx, ecz, 20.5);
            }
            if (minAlivePlayerDistXZ(ow, ext[0], ext[2]) < offscreenMinR) continue;
            double d = Math.hypot(ext[0] - ecx, ext[2] - ecz);
            if (d < altBestD) {
                altBestD = d;
                float yaw = (float) Math.toDegrees(Math.atan2(-(ecx - ext[0]), ecz - ext[2]));
                altBest = new HighwaySpawnPoint(ext[0], ext[1], ext[2], yaw, se.id(), true);
            }
        }
        if (altBest != null) return altBest;

        double fx = ecx + rx * 170.0;
        double fz = ecz + rz * 170.0;
        double fy = anchorEnemyOp.originY() + 1.0;
        float yaw = (float) Math.toDegrees(Math.atan2(-(ecx - fx), ecz - fz));
        return new HighwaySpawnPoint(fx, fy, fz, yaw, anchorEnemyOp.id(), false);
    }

    public static String spawnShuttleWithSquad(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.Faction faction,
            String vehicleEntityId, List<String> roles,
            double ox, double oy, double oz,
            String originStopId, String dropStopId, String peerOutpostId,
            boolean isBloodMoon
    ) {
        return spawnShuttleWithSquad(ow, data, faction, vehicleEntityId, roles,
                ox, oy, oz, 0.0f, originStopId, dropStopId, peerOutpostId, isBloodMoon, false, "");
    }

    public static String spawnShuttleWithSquad(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.Faction faction,
            String vehicleEntityId, List<String> roles,
            double ox, double oy, double oz,
            float initialHeadingYaw,
            String originStopId, String dropStopId, String peerOutpostId,
            boolean isBloodMoon, boolean passengersAreGarrison, String garrisonOutpostId
    ) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        CompanionConfig compCfg = StarfallConfig.get().companions();
        boolean friendly = faction == WarfrontStore.Faction.FRIENDLY;
        String apcId = ws.allocateUnitId(friendly ? "fa" : "ea");
        String squadId = ws.allocateSquadId(passengersAreGarrison ? "gar" : (friendly ? "fsq" : "esq"));
        int day = Math.max(1, data.getDayNumber());

        // For off-screen enemy reinforcements, stay virtualized until crossing effMatR into player view
        boolean allowMatNow = true;
        if (!friendly && !isBloodMoon && ow != null && ow.getServer() != null) {
            boolean hasAnyAlivePlayer = false;
            boolean playerInMatRange = false;
            int simDist = ow.getServer().getPlayerList().getSimulationDistance();
            double effMatR = Math.max(80.0, Math.min(cfg.materializeRadius(), Math.max(1, simDist - 1) * 16.0));
            for (ServerPlayer sp : ow.getServer().getPlayerList().getPlayers()) {
                if (!isOverworldObserver(sp, ow)) continue;
                hasAnyAlivePlayer = true;
                if (Math.hypot(sp.getX() - ox, sp.getZ() - oz) <= effMatR) {
                    playerInMatRange = true;
                    break;
                }
            }
            if (hasAnyAlivePlayer && !playerInMatRange) {
                allowMatNow = false;
            }
        }

        WarfrontStore.SquadUnitRecord apc = new WarfrontStore.SquadUnitRecord(apcId);
        apc.faction = faction;
        apc.squadId = squadId;
        apc.roleId = "shuttle_apc";
        apc.entityType = vehicleEntityId;
        apc.x = ox; apc.y = oy; apc.z = oz;
        apc.headingYaw = initialHeadingYaw;
        apc.maxHp = friendly ? 200.0f : 160.0f;
        apc.hp = apc.maxHp;
        apc.targetOutpostId = dropStopId == null ? "" : dropStopId;
        apc.originStopId = originStopId == null ? "" : originStopId;
        apc.patrolPeerOutpostId = peerOutpostId == null ? "" : peerOutpostId;
        apc.isVehicle = true;
        apc.isShuttleApc = true;
        apc.shuttleReturning = false;
        apc.isBloodMoonUnit = isBloodMoon;
        apc.alive = true;
        apc.createdDay = day;

        Entity apcEnt = allowMatNow ? materializeVehicle(ow, apc, friendly) : null;
        apc.virtualized = (apcEnt == null);
        if (!allowMatNow) apc.entityUuid = "";
        ws.putUnit(apc);

        var diffPreset = StarfallConfig.get().core().difficulties().get(data.getDifficulty().id());
        double hpMult = diffPreset != null ? diffPreset.mobHpMult() : 1.0;
        int count = Math.min(4, roles.size());
        for (int i = 0; i < count; i++) {
            String roleId = roles.get(i);
            WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord(ws.allocateUnitId(passengersAreGarrison ? "eg" : (friendly ? "fu" : "eu")));
            u.faction = faction;
            u.squadId = squadId;
            u.slotIndex = i;
            u.ridingVehicleId = apcId;
            u.entityType = "easy_npc:humanoid";
            u.x = ox; u.y = oy; u.z = oz;
            u.headingYaw = initialHeadingYaw;
            u.targetOutpostId = passengersAreGarrison && garrisonOutpostId != null && !garrisonOutpostId.isBlank()
                    ? garrisonOutpostId : (dropStopId == null ? "" : dropStopId);
            u.originStopId = friendly ? (dropStopId == null ? "" : dropStopId) : (originStopId == null ? "" : originStopId);
            u.patrolPeerOutpostId = peerOutpostId == null ? "" : peerOutpostId;
            u.laneKey = passengersAreGarrison && garrisonOutpostId != null ? garrisonOutpostId : (originStopId == null ? "" : originStopId);
            u.isGarrison = passengersAreGarrison;
            u.isBloodMoonUnit = isBloodMoon;
            u.alive = true;
            u.createdDay = day;
            if (friendly) {
                CompanionConfig.RoleDef rDef = compCfg.role(roleId);
                if (rDef == null) rDef = compCfg.role("rifleman");
                if (rDef == null) continue;
                u.roleId = rDef.roleId();
                u.maxHp = (float) rDef.maxHp();
                u.hp = u.maxHp;
                u.ammoInMag = rDef.magSize();
                Entity ent = allowMatNow ? materializeInfantry(ow, data, u, rDef.label(), rDef.maxHp(), rDef.armor(), rDef.moveSpeed(), rDef.gunId(), true) : null;
                u.virtualized = (ent == null);
                if (!allowMatNow) u.entityUuid = "";
                if (ent != null && apcEnt != null) {
                    ent.addTag(TAG_WF_SEAT_PREFIX + (i + 1));
                    ent.startRiding(apcEnt, true);
                }
            } else {
                WarfrontConfig.EnemyRoleDef er = cfg.enemyRole(roleId);
                if (er == null) continue;
                u.roleId = er.roleId();
                u.maxHp = (float) (er.maxHp() * hpMult);
                u.hp = u.maxHp;
                u.ammoInMag = er.magSize();
                String eLabel = passengersAreGarrison ? ("§c[駐軍] " + er.label()) : er.label();
                Entity ent = allowMatNow ? materializeInfantry(ow, data, u, eLabel, u.maxHp, er.armor(), er.moveSpeed(), er.gunId(), false) : null;
                u.virtualized = (ent == null);
                if (!allowMatNow) u.entityUuid = "";
                if (ent != null && apcEnt != null) {
                    ent.addTag(TAG_WF_SEAT_PREFIX + (i + 1));
                    ent.startRiding(apcEnt, true);
                }
            }
            ws.putUnit(u);
        }
        if (apcEnt != null) updateShuttleDisplayName(ws, apcEnt, apc);
        data.setDirty();
        return apcId;
    }

    public static int dismountShuttlePassengers(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord apc, boolean destroyedBlast
    ) {
        if (apc == null) return 0;
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry opDrop = apc.targetOutpostId != null && !apc.targetOutpostId.isBlank()
                ? reg.get(apc.targetOutpostId) : null;
        double rad = Math.toRadians(apc.headingYaw);
        double fx = -Math.sin(rad);
        double fz = Math.cos(rad);
        double nx = -fz;
        double nz = fx;
        boolean isOutpostDrop = opDrop != null && (opDrop.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                || opDrop.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
        double ocx = isOutpostDrop ? (opDrop.minX() + opDrop.maxX()) * 0.5 + 0.5 : 0.0;
        double ocz = isOutpostDrop ? (opDrop.minZ() + opDrop.maxZ()) * 0.5 + 0.5 : 0.0;
        double apcDistToOp = isOutpostDrop ? Math.hypot(apc.x - ocx, apc.z - ocz) : Double.MAX_VALUE;
        boolean nearOutpostDrop = isOutpostDrop && apcDistToOp <= 30.0;
        double dropBaseX = apc.x;
        double dropBaseZ = apc.z;
        double ringUx = fx;
        double ringUz = fz;
        double ringTx = nx;
        double ringTz = nz;
        if (nearOutpostDrop) {
            if (apcDistToOp > 1e-4) {
                ringUx = (apc.x - ocx) / apcDistToOp;
                ringUz = (apc.z - ocz) / apcDistToOp;
            } else {
                ringUx = 1.0;
                ringUz = 0.0;
            }
            ringTx = -ringUz;
            ringTz = ringUx;
            double clampedBaseR = Math.max(OUTPOST_RING_MIN_R + 1.0, Math.min(20.2, apcDistToOp));
            dropBaseX = ocx + ringUx * clampedBaseR;
            dropBaseZ = ocz + ringUz * clampedBaseR;
        }
        int dismounted = 0;

        for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
            if (!u.alive || !apc.id.equals(u.ridingVehicleId)) continue;
            u.ridingVehicleId = "";
            int s = Math.floorMod(u.slotIndex, 4);
            double dx;
            double dz;
            if (nearOutpostDrop) {
                double side = (s % 2 == 0) ? 2.0 : -2.0;
                double row = (s / 2 == 0) ? -1.0 : 1.1;
                dx = dropBaseX + ringTx * side + ringUx * row;
                dz = dropBaseZ + ringTz * side + ringUz * row;
            } else {
                double side = (s % 2 == 0) ? 2.4 : -2.4;
                double row = (s / 2 == 0) ? 0.8 : -1.8;
                dx = apc.x + nx * side + fx * row;
                dz = apc.z + nz * side + fz * row;
            }
            if (isOutpostDrop) {
                if (nearOutpostDrop) {
                    boolean isCircular49 = (opDrop.maxX() - opDrop.minX()) >= 44 && (opDrop.maxZ() - opDrop.minZ()) >= 44;
                    if (isCircular49) {
                        int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(opDrop);
                        double wallR = Math.min(keep[2] - keep[0], keep[3] - keep[1]) * 0.5;
                        // All standard 49x49 outposts have a circular r=17m fortress wall; clamp radially
                        // to [minSafeR, 22.5] so non-cardinal/diagonal dismounts never collapse onto r=22.5m.
                        double minSafeR = Math.max(OUTPOST_RING_MIN_R, wallR + 1.5);
                        double[] clamped = clampToOutpostRing(dx, dz, ocx, ocz, minSafeR, 22.5);
                        dx = clamped[0];
                        dz = clamped[1];
                    } else {
                        double[] safe = pushOutsideOutpostKeepout(opDrop, dx, dz, 2.0);
                        dx = safe[0];
                        dz = safe[1];
                    }
                } else {
                    double[] safe = pushOutsideOutpostKeepout(opDrop, dx, dz, 2.0);
                    dx = safe[0];
                    dz = safe[1];
                }
            }
            double dy = apc.y;
            if (!nearOutpostDrop) {
                double[] safeDrop = clampOffsetToWalkableFloor(ow, apc.x, apc.y, apc.z, dx - apc.x, dz - apc.z);
                dx = safeDrop[0];
                dy = safeDrop[1];
                dz = safeDrop[2];
            } else {
                double ly = scanLocalWalkableColumnY(ow, Mth.floor(dx), Mth.floor(dz), Mth.floor(apc.y), 3, 5);
                if (!Double.isNaN(ly)) {
                    dy = ly;
                } else {
                    // Try nearby walkable points along the outpost ring before falling back to apc position
                    boolean foundRing = false;
                    double baseAng = Math.atan2(dz - ocz, dx - ocx);
                    double baseR = Math.max(OUTPOST_RING_MIN_R, Math.min(22.5, Math.hypot(dx - ocx, dz - ocz)));
                    double[] dAngs = {0.08, -0.08, 0.16, -0.16, 0.24, -0.24};
                    for (double da : dAngs) {
                        double px = ocx + Math.cos(baseAng + da) * baseR;
                        double pz = ocz + Math.sin(baseAng + da) * baseR;
                        double ply = scanLocalWalkableColumnY(ow, Mth.floor(px), Mth.floor(pz), Mth.floor(apc.y), 3, 5);
                        if (!Double.isNaN(ply)) {
                            dx = px;
                            dy = ply;
                            dz = pz;
                            foundRing = true;
                            break;
                        }
                    }
                    if (!foundRing) {
                        double[] safeDrop = clampOffsetToWalkableFloor(ow, apc.x, apc.y, apc.z, dx - apc.x, dz - apc.z);
                        double[] reClamped = clampToOutpostRing(safeDrop[0], safeDrop[2], ocx, ocz, OUTPOST_RING_MIN_R, 22.5);
                        dx = reClamped[0];
                        dy = safeDrop[1];
                        dz = reClamped[1];
                    }
                }
            }
            u.x = dx; u.y = dy; u.z = dz;
            if (u.faction == WarfrontStore.Faction.FRIENDLY) {
                String adv = (u.patrolPeerOutpostId != null && !u.patrolPeerOutpostId.isBlank())
                        ? u.patrolPeerOutpostId : apc.patrolPeerOutpostId;
                boolean advInvalid = adv == null || adv.isBlank()
                        || (!"hq".equals(adv) && (reg.get(adv) == null
                        || (ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS
                        && reg.get(adv).kind() != StructureRegistry.StructureKind.OUTPOST_ENEMY)));
                if (advInvalid) {
                    adv = resolveFriendlyInfantryAdvanceTargetId(data, ws, apc.targetOutpostId);
                }
                if (opDrop != null && opDrop.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                    u.originStopId = opDrop.id();
                }
                if (adv != null && !adv.isBlank()) {
                    u.targetOutpostId = adv;
                }
                u.patrolPeerOutpostId = "";
                u.patrolReverse = false;
            }
            if (destroyedBlast) {
                u.hp = Math.max(1.0f, u.hp - u.maxHp * 0.40f);
            }
            Entity ent = findEntity(ow, u.entityUuid);
            if (ent != null) {
                ent.stopRiding();
                for (int k = 1; k <= 4; k++) ent.removeTag(TAG_WF_SEAT_PREFIX + k);
                ent.teleportTo(dx, dy, dz);
                if (destroyedBlast && ent instanceof LivingEntity le) {
                    le.hurt(ow.damageSources().explosion(null, null), u.maxHp * 0.40f);
                }
            }
            cleanupUnitCaches(u.id, null);
            dismounted++;
        }
        if (dismounted > 0 && apc.squadId != null && !apc.squadId.isBlank()) {
            SQUAD_ROUTE_CACHE.remove(apc.squadId);
        }

        if (!destroyedBlast && apc.alive && apc.isShuttleApc && !apc.shuttleReturning) {
            apc.shuttleReturning = true;
            apc.targetOutpostId = (apc.originStopId != null && !apc.originStopId.isBlank()) ? apc.originStopId : "hq";
            apc.patrolPeerOutpostId = "";
            apc.shuttleAgeTicks = 0;
            ENEMY_SHUTTLE_RETREAT_GOAL.remove(apc.id);
            UNIT_ROUTE_CACHE.remove(apc.id);
            UNIT_WP_IDX.remove(apc.id);
            UNIT_ROUTE_GEN.remove(apc.id);
        }
        if (apc.isShuttleApc) {
            VEHICLE_YIELDING_IDS.remove(apc.id);
            Entity apcEnt = findEntity(ow, apc.entityUuid);
            if (apcEnt != null) updateShuttleDisplayName(ws, apcEnt, apc);
        }
        if (dismounted > 0) {
            data.setDirty();
        }
        return dismounted;
    }

    private static void recycleShuttle(ServerLevel ow, WarfrontStore ws, WarfrontStore.SquadUnitRecord apc) {
        if (apc == null) return;
        String sqId = apc.squadId;
        apc.alive = false;
        discardUnitEntity(ow, ws, apc);
        ws.removeUnit(apc.id);
        evictSquadCachesIfEmpty(ws, sqId);
    }

    public static void evictSquadCachesIfEmpty(WarfrontStore ws, String squadId) {
        if (squadId == null || squadId.isBlank()) return;
        if (ws != null) {
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (u.alive && squadId.equals(u.squadId)) {
                    return;
                }
            }
        }
        SQUAD_ROUTE_CACHE.remove(squadId);
        SQUAD_FOCUS_TARGET.remove(squadId);
        SQUAD_FOCUS_TICK.remove(squadId);
    }

    static void clearVehicleStepTickForTest(String unitId) {
        if (unitId == null) return;
        LAST_VEHICLE_BASE_TICK.remove(unitId);
        VEHICLE_LAST_STEP_TICK.remove(unitId);
    }

    static long getLastVehicleBaseTick(String unitId) {
        return unitId == null ? -1L : LAST_VEHICLE_BASE_TICK.getOrDefault(unitId, -1L);
    }

    public static void cleanupUnitCaches(String unitId, String entityUuid) {
        if (unitId != null) {
            UNIT_LAST_MAT_TICK.remove(unitId);
            VEHICLE_LAST_STEP_TICK.remove(unitId);
            LAST_VEHICLE_BASE_TICK.remove(unitId);
            VEHICLE_SPEED_MAP.remove(unitId);
            VEHICLE_LATERAL_OFFSET.remove(unitId);
            VEHICLE_YIELDING_IDS.remove(unitId);
            UNIT_ROUTE_CACHE.remove(unitId);
            UNIT_WP_IDX.remove(unitId);
            UNIT_ROUTE_GEN.remove(unitId);
            UNIT_LAST_NAV_TICK.remove(unitId);
            UNIT_LAST_POS.remove(unitId);
            UNIT_STUCK_SINCE_TICK.remove(unitId);
            UNIT_NO_LOS_PURSUIT_TICKS.remove(unitId);
            UNIT_IGNORED_TARGETS.remove(unitId);
            UNIT_FOCUS_TARGET.remove(unitId);
            UNIT_EMPTY_SCAN_TICK.remove(unitId);
            ENEMY_SHUTTLE_RETREAT_GOAL.remove(unitId);
            ENEMY_SHUTTLE_RETREAT_EVAL_TICK.remove(unitId);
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
        ENEMY_SHUTTLE_RETREAT_GOAL.clear();
        ENEMY_SHUTTLE_RETREAT_EVAL_TICK.clear();
        cachedHoldOutpostGoal = null;
        cachedSafeHqRallyGoal = null;
    }

    public static void discardUnitEntity(ServerLevel ow, WarfrontStore ws, WarfrontStore.SquadUnitRecord u) {
        if (u == null) return;
        cleanupUnitCaches(u.id, u.entityUuid);
        if (u.entityUuid != null && !u.entityUuid.isBlank()) {
            Entity e = findEntity(ow, u.entityUuid);
            if (e != null) {
                if (u.isVehicle) {
                    for (Entity p : new java.util.ArrayList<>(e.getPassengers())) {
                        if (p.getTags().contains(TAG_WF_DRIVER)) {
                            p.stopRiding();
                            p.discard();
                        }
                    }
                }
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
        LAST_VEHICLE_BASE_TICK.put(uid, gt);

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

        Vec3 goal = resolveObjectivePos(ow, data, u);
        if (goal == null) {
            VEHICLE_YIELDING_IDS.remove(uid);
            return;
        }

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
                boolean isOpenWater = !ow.areEntitiesLoaded(ChunkPos.asLong(wCheck))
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
            if (u.isShuttleApc && u.shuttleReturning && u.faction == WarfrontStore.Faction.ENEMY && u.shuttleAgeTicks >= 40) {
                // Returning enemy shuttle caught briefly off-edge: nudge smoothly away on walkable exterior ground while async route completes
                double gdx = goal.x - u.x;
                double gdz = goal.z - u.z;
                double gDist = Math.hypot(gdx, gdz);
                if (gDist > 1.0) {
                    double targetYaw = Math.toDegrees(Math.atan2(-gdx, gdz));
                    double diff = ConvoyKinematicsLogic.wrapDeg(targetYaw - u.headingYaw);
                    float nextYaw = (float) (u.headingYaw + Math.max(-9.0, Math.min(9.0, diff)));
                    double spd = Math.abs(diff) > 55.0 ? 0.09 : 0.22;
                    double rad = Math.toRadians(nextYaw);
                    double nx = u.x - Math.sin(rad) * spd;
                    double nz = u.z + Math.cos(rad) * spd;
                    double[] safe = clampCombatTargetOutsideOutposts(data, nx, nz);
                    double rawMoveD = Math.hypot(safe[0] - u.x, safe[1] - u.z);
                    if (rawMoveD > Math.max(spd, 0.25)) {
                        // Already parked inside an outpost keepout in an existing save: step gradually outward at spd
                        double pDx = safe[0] - u.x;
                        double pDz = safe[1] - u.z;
                        nextYaw = (float) Math.toDegrees(Math.atan2(-pDx, pDz));
                        safe[0] = u.x + (pDx / rawMoveD) * spd;
                        safe[1] = u.z + (pDz / rawMoveD) * spd;
                    }
                    StructureRegistry nReg = data.getStructureRegistry();
                    boolean inBlockedStruct = SupplyConvoyManager.isInsideHqBounds(nReg, safe[0], safe[1]);
                    if (!inBlockedStruct) {
                        for (StructureRegistry.StructureEntry se : nReg.listByKind(StructureRegistry.StructureKind.CITADEL_SHELL)) {
                            if (se.containsXZ(Mth.floor(safe[0]), Mth.floor(safe[1]))) {
                                inBlockedStruct = true;
                                break;
                            }
                        }
                    }
                    int sbx = Mth.floor(safe[0]);
                    int sbz = Mth.floor(safe[1]);
                    int sChunkX = sbx >> 4;
                    int sChunkZ = sbz >> 4;
                    boolean entitiesLoaded = ow.areEntitiesLoaded(ChunkPos.asLong(sChunkX, sChunkZ));
                    boolean chunkPresent = entitiesLoaded || ow.hasChunk(sChunkX, sChunkZ);
                    double nextY = u.y;
                    boolean supportOk = false;
                    if (entitiesLoaded) {
                        nextY = SupplyConvoyManager.scanColumnSupportY(ow, sbx, sbz, u.y);
                        BlockPos supBp = BlockPos.containing(safe[0], nextY - 0.1, safe[1]);
                        var supState = ow.getBlockState(supBp);
                        boolean liquidAtNext = !supState.getFluidState().isEmpty()
                                || !ow.getBlockState(BlockPos.containing(safe[0], Math.floor(nextY - 0.1) + 1.0, safe[1])).getFluidState().isEmpty();
                        boolean hasSolidSupport = !supState.getCollisionShape(ow, supBp).isEmpty()
                                && (!com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(supState)
                                || com.starfall.bastion.defense.MffsAllyFilter.isEnemyCitadelField(supBp));
                        boolean boxClear = ow.noCollision(veh, veh.getBoundingBox().move(safe[0] - u.x, nextY - u.y, safe[1] - u.z));
                        supportOk = !liquidAtNext && hasSolidSupport && boxClear;
                    } else if (chunkPresent) {
                        // Border chunk (128m-160m) loaded for blocks but not entity-ticking: scan terrain directly without force-loading
                        int startY = Math.min(ow.getMaxBuildHeight() - 3, Mth.floor(u.y) + 2);
                        int endY = Math.max(48, Mth.floor(u.y) - 3);
                        for (int sy = startY; sy >= endY; sy--) {
                            BlockPos bp = new BlockPos(sbx, sy, sbz);
                            var bs = ow.getBlockState(bp);
                            if (bs.isAir() || !bs.getFluidState().isEmpty()) continue;
                            if (com.starfall.bastion.defense.MffsShieldService.isForceFieldBlock(bs)
                                    && !com.starfall.bastion.defense.MffsAllyFilter.isEnemyCitadelField(bp)) continue;
                            var shape = bs.getCollisionShape(ow, bp);
                            if (shape.isEmpty()) continue;
                            if (hasWalkableHeadroom(ow, sbx, sy + 1, sbz)
                                    && hasWalkableHeadroom(ow, sbx, sy + 2, sbz)) {
                                // Check left/right vehicle shoulders (±1.0m) so border nudges never clip into walls/overhangs
                                double bRad = Math.toRadians(nextYaw);
                                int lbx = Mth.floor(safe[0] + Math.cos(bRad));
                                int lbz = Mth.floor(safe[1] + Math.sin(bRad));
                                int rbx = Mth.floor(safe[0] - Math.cos(bRad));
                                int rbz = Mth.floor(safe[1] - Math.sin(bRad));
                                if (ow.hasChunk(lbx >> 4, lbz >> 4) && ow.hasChunk(rbx >> 4, rbz >> 4)
                                        && hasWalkableHeadroom(ow, lbx, sy + 1, lbz)
                                        && hasWalkableHeadroom(ow, lbx, sy + 2, lbz)
                                        && hasWalkableHeadroom(ow, rbx, sy + 1, rbz)
                                        && hasWalkableHeadroom(ow, rbx, sy + 2, rbz)) {
                                    nextY = sy + shape.max(net.minecraft.core.Direction.Axis.Y);
                                    supportOk = true;
                                    break;
                                }
                            }
                        }
                    }
                    double movedD = Math.hypot(safe[0] - u.x, safe[1] - u.z);
                    if (!inBlockedStruct && supportOk && Math.abs(nextY - u.y) <= 1.5 && movedD > 0.02 && movedD <= Math.max(spd + 0.05, 0.45)) {
                        VEHICLE_YIELDING_IDS.remove(uid);
                        u.headingYaw = nextYaw;
                        u.x = safe[0];
                        u.z = safe[1];
                        u.y = nextY;
                        curSpd = Math.min(spd, movedD);
                        VEHICLE_SPEED_MAP.put(uid, curSpd);
                        veh.setPos(u.x, u.y, u.z);
                        veh.setYRot(u.headingYaw);
                        veh.setXRot(0.0f);
                        veh.setDeltaMovement(0.0, 0.0, 0.0);
                        veh.setOnGround(true);
                        veh.fallDistance = 0.0f;
                        return;
                    }
                    if (!supportOk && Math.abs(diff) > 15.0) {
                        // Rotate in place toward the retreat vector so obstacles directly ahead never freeze turning
                        u.headingYaw = nextYaw;
                    }
                }
            }
            // Hold stationary when route is unavailable — NEVER drive straight through walls!
            VEHICLE_YIELDING_IDS.remove(uid);
            curSpd = Math.max(0.0, curSpd - 0.04);
            VEHICLE_SPEED_MAP.put(uid, curSpd);
            veh.setYRot(u.headingYaw);
            veh.setDeltaMovement(0.0, 0.0, 0.0);
            veh.setXRot(0.0f);
            return;
        }
        int wpIdx = Math.min(Math.max(0, UNIT_WP_IDX.getOrDefault(u.id, 0)), route.size() - 1);
        wpIdx = advanceWaypointIndexLookahead(route, wpIdx, u.x, u.z, 5.5);
        UNIT_WP_IDX.put(uid, wpIdx);
        double[] prevWp = wpIdx > 0 ? route.get(wpIdx - 1) : new double[]{u.x, u.y, u.z};
        double[] targetWp = route.get(wpIdx);
        double dGoal = Math.hypot(targetWp[0] - u.x, targetWp[2] - u.z);
        double stopDist = u.isShuttleApc ? 7.0 : 10.0;
        boolean atEnd = wpIdx >= Math.max(0, route.size() - 1) && dGoal <= stopDist;

        // Pure-transport shuttles skip combat stops; spearhead combat vehicles hold at 26m to engage
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        double baseCruiseSpeed = u.isShuttleApc ? SHUTTLE_PHYSICAL_SPEED : SPEARHEAD_PHYSICAL_SPEED;
        double desiredSpeed = atEnd ? 0.0 : baseCruiseSpeed;
        if (!u.isShuttleApc) {
            String cachedTargetUuid = SQUAD_FOCUS_TARGET.get(u.squadId);
            if (cachedTargetUuid != null) {
                Entity tEnt = findEntity(ow, cachedTargetUuid);
                if (tEnt != null && isValidOpponent(tEnt, friendly) && tEnt.distanceToSqr(veh) <= 26.0 * 26.0
                        && hasCleanLineOfSight(ow, veh, tEnt, false, 3.6f)) {
                    desiredSpeed = 0.0;
                }
            }
        }

        // Unified bidirectional right-hand passing & same-direction car-following across ALL ground kinematic vehicles
        StructureRegistry reg = data.getStructureRegistry();
        boolean inHq = SupplyConvoyManager.isInsideHqBounds(reg, u.x, u.z);
        boolean selfNarrow = SupplyConvoyManager.isPointOnNarrowRoadSpan(reg, u.x, u.z);
        double distFromStart = Math.hypot(u.x - route.get(0)[0], u.z - route.get(0)[2]);
        double[] endWp = route.get(route.size() - 1);
        double distToEnd = Math.hypot(endWp[0] - u.x, endWp[2] - u.z);
        double nextLat = 0.0;
        boolean yieldingTraffic = false;
        if (!atEnd) {
            List<ConvoyKinematicsLogic.TrafficAgent> agents = SupplyConvoyManager.collectGroundTrafficAgents(data);
            ConvoyKinematicsLogic.TrafficAdjustment traffic = ConvoyKinematicsLogic.evaluateTrafficInteraction(
                    "wf:" + u.id, u.x, u.z, u.headingYaw, desiredSpeed,
                    inHq ? 0 : 1, inHq, selfNarrow, distFromStart, distToEnd, agents
            );
            desiredSpeed = traffic.maxSpeed();
            yieldingTraffic = traffic.yielding();
            double prevLat = VEHICLE_LATERAL_OFFSET.getOrDefault(uid, 0.0);
            nextLat = ConvoyKinematicsLogic.rampLateralOffset(prevLat, traffic.targetLateralOffsetD(), MAX_LATERAL_STEP_PER_TICK);
            VEHICLE_LATERAL_OFFSET.put(uid, nextLat);
        } else {
            VEHICLE_LATERAL_OFFSET.put(uid, 0.0);
        }
        if (yieldingTraffic) {
            VEHICLE_YIELDING_IDS.add(uid);
        } else {
            VEHICLE_YIELDING_IDS.remove(uid);
        }

        double steerDeg = 0.0;
        if (!atEnd && dGoal > 0.8) {
            // Apply right-hand lateral offset along segment right-hand normal (-tz, tx)
            double segDx = targetWp[0] - prevWp[0];
            double segDz = targetWp[2] - prevWp[2];
            double segLen = Math.hypot(segDx, segDz);
            double txDir;
            double tzDir;
            if (segLen > 0.25) {
                txDir = segDx / segLen;
                tzDir = segDz / segLen;
            } else {
                txDir = (targetWp[0] - u.x) / dGoal;
                tzDir = (targetWp[2] - u.z) / dGoal;
            }
            double rightX = -tzDir;
            double rightZ = txDir;
            double aimX = targetWp[0] + rightX * nextLat;
            double aimZ = targetWp[2] + rightZ * nextLat;

            double targetYaw = Math.toDegrees(Math.atan2(-(aimX - u.x), aimZ - u.z));
            double diff = ConvoyKinematicsLogic.wrapDeg(targetYaw - u.headingYaw);
            steerDeg = Math.max(-28.0, Math.min(28.0, diff));
            boolean fastRetreatTurn = u.isShuttleApc && u.shuttleReturning;
            double maxTurn = fastRetreatTurn ? (Math.abs(diff) > 35.0 ? 9.0 : 5.5) : (desiredSpeed > 0.01 ? 5.5 : 3.5);
            u.headingYaw = (float) (u.headingYaw + Math.max(-maxTurn, Math.min(maxTurn, diff)));
            if (Math.abs(diff) > 55.0) {
                double minTurnSpeed = fastRetreatTurn ? 0.09 : 0.06;
                desiredSpeed = Math.min(desiredSpeed, minTurnSpeed);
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
        activeWarfrontTicks++;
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
        int simDist = srv.getPlayerList().getSimulationDistance();
        double effMatR = Math.max(80.0, Math.min(cfg.materializeRadius(), Math.max(1, simDist - 1) * 16.0));
        double effDematR = Math.max(cfg.dematerializeRadius(), effMatR + 24.0);
        double vehDematR = Math.max(effDematR, Math.min(192.0, srv.getPlayerList().getViewDistance() * 16.0));
        double matR2 = effMatR * effMatR;
        double dematR2 = effDematR * effDematR;
        double vehDematR2 = vehDematR * vehDematR;
        List<ServerPlayer> players = srv.getPlayerList().getPlayers();
        boolean hasAlivePlayer = false;
        for (ServerPlayer sp : players) {
            if (isOverworldObserver(sp, ow)) {
                hasAlivePlayer = true;
                break;
            }
        }

        int listSize = list.size();
        // Precompute per-unit observer camera XZ distance squared and dismounted squad grouping for cohesive virtualization
        double[] unitPlayerD2 = new double[listSize];
        Map<String, List<Integer>> dismountedBySquad = new HashMap<>();
        for (int i = 0; i < listSize; i++) {
            WarfrontStore.SquadUnitRecord r = list.get(i);
            double md2 = Double.MAX_VALUE;
            if (r.alive) {
                md2 = computeMinObserverDistSq(ow, players, r.x, r.z);
                if (!r.isVehicle && (r.ridingVehicleId == null || r.ridingVehicleId.isBlank())
                        && r.squadId != null && !r.squadId.isBlank()) {
                    dismountedBySquad.computeIfAbsent(r.squadId, k -> new ArrayList<>(4)).add(i);
                }
            }
            unitPlayerD2[i] = md2;
        }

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
                        WarfrontConfig.EnemyRoleDef erReload = cfg.enemyRole(u.roleId);
                        u.ammoInMag = erReload != null ? erReload.magSize() : 30;
                    }
                }
            }
            // Non-ticking chunk (128m-152m dead ring) fallback: mirror SupplyConvoyManager and step
            // materialized vehicles every server tick (20 TPS), NOT gated by AI slice stride!
            if (!u.virtualized && u.isVehicle && LAST_VEHICLE_BASE_TICK.getOrDefault(u.id, -1L) != ow.getGameTime()) {
                Entity vEnt = findEntity(ow, u.entityUuid);
                if (vEnt != null && vEnt.isAlive()) {
                    onWarfrontVehiclePreBaseTick(vEnt);
                    if (!u.alive || !vEnt.isAlive()) continue;
                    u.x = vEnt.getX();
                    u.y = vEnt.getY();
                    u.z = vEnt.getZ();
                    if (!ow.isPositionEntityTicking(vEnt.blockPosition())) {
                        for (Entity pax : vEnt.getPassengers()) {
                            vEnt.positionRider(pax);
                        }
                    }
                    if (vEnt instanceof VehicleEntity ve) {
                        u.maxHp = Math.max(20.0f, ve.getMaxHealth());
                        u.hp = ve.getHealth();
                    }
                }
            }
            if ((idx % stride) != (tickCounter % stride)) continue;

            // Compute squad-cohesive distance to nearest player for virtualization gating (within 40m squad cohesion)
            double minPlayerD2 = unitPlayerD2[idx];
            if (!u.isVehicle && (u.ridingVehicleId == null || u.ridingVehicleId.isBlank())
                    && u.squadId != null && !u.squadId.isBlank()) {
                List<Integer> mates = dismountedBySquad.get(u.squadId);
                if (mates != null && mates.size() > 1) {
                    for (int mIdx : mates) {
                        if (mIdx == idx) continue;
                        WarfrontStore.SquadUnitRecord m = list.get(mIdx);
                        double mdx = m.x - u.x;
                        double mdz = m.z - u.z;
                        if (mdx * mdx + mdz * mdz <= 40.0 * 40.0 && unitPlayerD2[mIdx] < minPlayerD2) {
                            minPlayerD2 = unitPlayerD2[mIdx];
                        }
                    }
                }
            }
            boolean keepLoaded = u.isContractTarget || u.isBloodMoonUnit || minPlayerD2 <= matR2;
            // Shuttle APC passenger sync & RTB recycle lifecycle
            if (u.isShuttleApc) {
                u.shuttleAgeTicks += stride;
                if (u.shuttleReturning) {
                    double minPlayerXZ = hasAlivePlayer ? minAlivePlayerDistXZ(ow, u.x, u.z) : Double.MAX_VALUE;
                    if (u.faction == WarfrontStore.Faction.ENEMY) {
                        boolean fastRecycle = (hasAlivePlayer && minPlayerXZ >= 160.0 && u.shuttleAgeTicks >= 20)
                                || (u.shuttleAgeTicks >= SHUTTLE_RETURN_MAX_TICKS && minPlayerXZ > 160.0)
                                || u.shuttleAgeTicks >= SHUTTLE_RETURN_MAX_TICKS * 3;
                        if (fastRecycle) {
                            recycleShuttle(ow, ws, u);
                            data.setDirty();
                            continue;
                        }
                        Vec3 homePos = resolveObjectivePos(ow, data, u);
                        boolean homeReached = u.shuttleAgeTicks >= 60 && homePos != null && Math.hypot(homePos.x - u.x, homePos.z - u.z) <= 18.0;
                        if (!hasAlivePlayer && homeReached) {
                            recycleShuttle(ow, ws, u);
                            data.setDirty();
                            continue;
                        }
                        if (homeReached) {
                            // Player pursued within 160m of retreat anchor: pick a farther off-screen rear highway point!
                            ENEMY_SHUTTLE_RETREAT_GOAL.remove(u.id);
                            UNIT_ROUTE_CACHE.remove(u.id);
                            UNIT_WP_IDX.remove(u.id);
                            UNIT_ROUTE_GEN.remove(u.id);
                        }
                    } else {
                        Vec3 homePos = resolveObjectivePos(ow, data, u);
                        boolean homeReached = u.shuttleAgeTicks >= 60 && homePos != null && Math.hypot(homePos.x - u.x, homePos.z - u.z) <= 18.0;
                        boolean outOfSight = hasAlivePlayer && minPlayerXZ > 196.0;
                        boolean maxAgeOffscreen = u.shuttleAgeTicks >= SHUTTLE_RETURN_MAX_TICKS
                                && (!hasAlivePlayer || minPlayerXZ > 160.0);
                        if (homeReached || outOfSight || maxAgeOffscreen) {
                            recycleShuttle(ow, ws, u);
                            data.setDirty();
                            continue;
                        }
                    }
                } else {
                    Vec3 dropPos = resolveObjectivePos(ow, data, u);
                    StructureRegistry.StructureEntry dropOp = (u.targetOutpostId != null && !u.targetOutpostId.isBlank() && !"hq".equals(u.targetOutpostId))
                            ? reg.get(u.targetOutpostId) : null;
                    boolean friendlyAssaultingEnemyOp = u.faction == WarfrontStore.Faction.FRIENDLY
                            && dropOp != null && dropOp.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY;
                    double distToDrop = dropPos != null ? Math.hypot(dropPos.x - u.x, dropPos.z - u.z) : Double.MAX_VALUE;
                    double distToOpCenter = dropOp != null
                            ? Math.hypot((dropOp.minX() + dropOp.maxX()) * 0.5 + 0.5 - u.x, (dropOp.minZ() + dropOp.maxZ()) * 0.5 + 0.5 - u.z)
                            : Double.MAX_VALUE;
                    boolean atDrop = distToDrop <= (friendlyAssaultingEnemyOp ? 18.0 : SHUTTLE_DISMOUNT_DIST)
                            || distToOpCenter <= (friendlyAssaultingEnemyOp ? 25.5 : 24.5);
                    boolean hullLow = u.hp <= u.maxHp * 0.70f;
                    double[] lastApcPos = UNIT_LAST_POS.get(u.id);
                    if (lastApcPos == null || Math.hypot(u.x - lastApcPos[0], u.z - lastApcPos[1]) > 0.75
                            || VEHICLE_YIELDING_IDS.contains(u.id)) {
                        UNIT_LAST_POS.put(u.id, new double[]{u.x, u.z});
                        UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
                    }
                    long stuckSince = UNIT_STUCK_SINCE_TICK.getOrDefault(u.id, activeWarfrontTicks);
                    long stuckDur = activeWarfrontTicks - stuckSince;
                    boolean stalledOutbound = u.shuttleAgeTicks >= SHUTTLE_OUTBOUND_MAX_TICKS
                            || (u.shuttleAgeTicks >= 600 && stuckDur >= SHUTTLE_STALL_THRESHOLD_TICKS)
                            || (u.shuttleAgeTicks >= 160 && stuckDur >= 80L && (distToOpCenter <= 38.0 || distToDrop <= 38.0));
                    boolean enemyNear = false;
                    if (!atDrop && !hullLow && !stalledOutbound) {
                        if (u.faction == WarfrontStore.Faction.ENEMY) {
                            boolean pastOriginClear = u.shuttleAgeTicks >= 60;
                            if (!pastOriginClear && u.originStopId != null && !u.originStopId.isBlank() && !"hq".equals(u.originStopId)) {
                                StructureRegistry.StructureEntry origOp = reg.get(u.originStopId);
                                if (origOp != null) {
                                    double ocx = (origOp.minX() + origOp.maxX()) * 0.5 + 0.5;
                                    double ocz = (origOp.minZ() + origOp.maxZ()) * 0.5 + 0.5;
                                    if (Math.hypot(u.x - ocx, u.z - ocz) >= 28.0) {
                                        pastOriginClear = true;
                                    }
                                }
                            }
                            if (pastOriginClear) {
                                double cR2 = 26.0 * 26.0;
                                for (WarfrontStore.SquadUnitRecord o : list) {
                                    if (!o.alive || o.faction != WarfrontStore.Faction.FRIENDLY || o.isShuttleApc) continue;
                                    if (o.ridingVehicleId != null && !o.ridingVehicleId.isBlank()) continue;
                                    if ((o.x - u.x) * (o.x - u.x) + (o.z - u.z) * (o.z - u.z) <= cR2) {
                                        enemyNear = true;
                                        break;
                                    }
                                }
                                if (!enemyNear) {
                                    for (ServerPlayer sp : players) {
                                        if (!sp.isAlive() || sp.level() != ow || sp.isSpectator() || sp.isCreative()) continue;
                                        if (com.starfall.bastion.core.DownedAndRelicManager.isPlayerDowned(srv, sp.getUUID())) continue;
                                        double dx = sp.getX() - u.x;
                                        double dz = sp.getZ() - u.z;
                                        if (dx * dx + dz * dz <= cR2) {
                                            enemyNear = true;
                                            break;
                                        }
                                    }
                                }
                                if (!enemyNear) {
                                    for (var comp : data.getCompanionStore().allCompanions()) {
                                        if (!comp.alive) continue;
                                        Entity cEnt = findEntity(ow, comp.entityUuid);
                                        if (cEnt == null) continue;
                                        double dx = cEnt.getX() - u.x;
                                        double dz = cEnt.getZ() - u.z;
                                        if (dx * dx + dz * dz <= cR2) {
                                            enemyNear = true;
                                            break;
                                        }
                                    }
                                }
                            }
                        } else if (distToDrop <= (friendlyAssaultingEnemyOp ? 42.0 : SHUTTLE_DROP_PROXIMITY_FOR_COMBAT)) {
                            double cR = friendlyAssaultingEnemyOp ? 28.0 : SHUTTLE_COMBAT_DISMOUNT_DIST;
                            double cR2 = cR * cR;
                            for (WarfrontStore.SquadUnitRecord o : list) {
                                if (!o.alive || o.faction == u.faction || o.isShuttleApc) continue;
                                if (o.ridingVehicleId != null && !o.ridingVehicleId.isBlank()) continue;
                                if ((o.x - u.x) * (o.x - u.x) + (o.z - u.z) * (o.z - u.z) <= cR2) {
                                    enemyNear = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (atDrop || hullLow || enemyNear || stalledOutbound) {
                        dismountShuttlePassengers(ow, data, u, false);
                    }
                }
            } else if (u.isVehicle && !u.isAirborne && !u.isNaval && countRidingPassengers(ws, u.id) > 0) {
                // Spearhead combat vehicle: dismount escort infantry near objective, hull <= 75%, or enemy <= 28m
                Vec3 dropPos = resolveObjectivePos(data, u);
                boolean atDrop = dropPos != null && Math.hypot(dropPos.x - u.x, dropPos.z - u.z) <= 28.0;
                boolean hullLow = u.hp <= u.maxHp * 0.75f;
                boolean enemyNear = false;
                if (!atDrop && !hullLow) {
                    for (WarfrontStore.SquadUnitRecord o : list) {
                        if (!o.alive || o.faction == u.faction || o.isShuttleApc) continue;
                        if (o.ridingVehicleId != null && !o.ridingVehicleId.isBlank()) continue;
                        if ((o.x - u.x) * (o.x - u.x) + (o.z - u.z) * (o.z - u.z) <= 28.0 * 28.0) {
                            enemyNear = true;
                            break;
                        }
                    }
                }
                if (atDrop || hullLow || enemyNear) {
                    dismountShuttlePassengers(ow, data, u, false);
                }
            } else if (u.ridingVehicleId != null && !u.ridingVehicleId.isBlank()) {
                WarfrontStore.SquadUnitRecord apcRec = ws.getUnit(u.ridingVehicleId);
                if (apcRec == null || !apcRec.alive) {
                    u.ridingVehicleId = "";
                } else {
                    u.x = apcRec.x;
                    u.y = apcRec.y;
                    u.z = apcRec.z;
                    Entity pEnt = findEntity(ow, u.entityUuid);
                    Entity apcEnt = findEntity(ow, apcRec.entityUuid);
                    if (pEnt == null && apcEnt != null && keepLoaded) {
                        int lastMat = UNIT_LAST_MAT_TICK.getOrDefault(u.id, -999);
                        if ((tickCounter - lastMat >= 20 || tickCounter < lastMat) && ow.areEntitiesLoaded(ChunkPos.asLong(BlockPos.containing(u.x, u.y, u.z)))) {
                            UNIT_LAST_MAT_TICK.put(u.id, tickCounter);
                            if (u.faction == WarfrontStore.Faction.FRIENDLY) {
                                CompanionConfig.RoleDef r = StarfallConfig.get().companions().role(u.roleId);
                                if (r != null) pEnt = materializeInfantry(ow, data, u, r.label(), r.maxHp(), r.armor(), r.moveSpeed(), r.gunId(), true);
                            } else {
                                WarfrontConfig.EnemyRoleDef er = cfg.enemyRole(u.roleId);
                                if (er != null) {
                                    String lbl = u.isHvtCommander ? "§4[HVT 指揮官]" : (u.isGarrison ? "§c[駐軍] " + er.label() : er.label());
                                    pEnt = materializeInfantry(ow, data, u, lbl, u.maxHp, er.armor(), er.moveSpeed(), er.gunId(), false);
                                }
                            }
                            u.virtualized = (pEnt == null);
                        }
                    }
                    if (pEnt != null && apcEnt != null && pEnt.getVehicle() != apcEnt) {
                        pEnt.addTag(TAG_WF_SEAT_PREFIX + (Math.floorMod(u.slotIndex, 4) + 1));
                        pEnt.startRiding(apcEnt, true);
                    } else if (apcEnt == null && pEnt != null) {
                        pEnt.stopRiding();
                        pEnt.discard();
                        u.entityUuid = "";
                        u.virtualized = true;
                    }
                    continue;
                }
            }

            double unitDematR2 = u.isVehicle ? vehDematR2 : dematR2;
            if (!u.virtualized && minPlayerD2 > unitDematR2 && !u.isContractTarget && !u.isBloodMoonUnit) {
                discardUnitEntity(ow, ws, u);
                continue;
            }

            Entity ent = findEntity(ow, u.entityUuid);
            boolean garrisonReady = !u.isGarrison || u.laneKey == null || u.laneKey.isBlank()
                    || reg.get(u.laneKey) == null || reg.get(u.laneKey).materialized();
            if (garrisonReady && u.isGarrison && ent == null && u.entityUuid.isEmpty() && u.hp >= u.maxHp - 0.5f && minPlayerD2 <= 72.0 * 72.0) {
                StructureRegistry.StructureEntry garOp = (u.laneKey != null && !u.laneKey.isBlank()) ? reg.get(u.laneKey) : null;
                if (garOp != null) {
                    double ocx = (garOp.minX() + garOp.maxX()) * 0.5 + 0.5;
                    double ocz = (garOp.minZ() + garOp.maxZ()) * 0.5 + 0.5;
                    if (Math.hypot(u.x - ocx, u.z - ocz) <= 32.0) {
                        garrisonReady = false; // Avoid popping never-materialized standing garrison directly beside a player
                    }
                }
            }
            if (ent == null && keepLoaded && garrisonReady) {
                int lastMat = UNIT_LAST_MAT_TICK.getOrDefault(u.id, -999);
                if (tickCounter - lastMat >= 20 || tickCounter < lastMat) {
                    UNIT_LAST_MAT_TICK.put(u.id, tickCounter);
                    if (ow.areEntitiesLoaded(ChunkPos.asLong(BlockPos.containing(u.x, u.y, u.z)))) {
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
                u.virtualized = true;
                if (u.isVehicle) {
                    VEHICLE_YIELDING_IDS.remove(u.id);
                }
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
                u.maxHp = Math.max(20.0f, ve.getMaxHealth());
                u.hp = ve.getHealth();
            }

            if (u.isVehicle) {
                if (LAST_VEHICLE_BASE_TICK.getOrDefault(u.id, -1L) != ow.getGameTime()) {
                    onWarfrontVehiclePreBaseTick(ent);
                    if (!u.alive || !ent.isAlive()) continue;
                    u.x = ent.getX();
                    u.y = ent.getY();
                    u.z = ent.getZ();
                }
                if (u.isShuttleApc) {
                    updateShuttleDisplayName(ws, ent, u);
                } else {
                    stepVehicleCombat(ow, data, ent, u);
                }
            } else if (ent instanceof Mob mob) {
                if (!ow.isPositionEntityTicking(mob.blockPosition())) {
                    stepVirtualMovement(ow, data, u, stride);
                    mob.moveTo(u.x, u.y, u.z, u.headingYaw, 0.0f);
                } else {
                    stepInfantryUnit(ow, data, mob, u, cfg, tickCounter, stride);
                }
            }
        }
        NEXT_NAV_UNIT_BY_PARITY[currentSliceParity] = BEST_DEF_ID_BY_PARITY[currentSliceParity];
        double totalMs = (System.nanoTime() - tStart) / 1_000_000.0;
        double dirMs = (tDir - tStart) / 1_000_000.0;
        if (totalMs >= maxTickMsSinceReset || totalMs > 2.8) {
            String curBreakdown = String.format(java.util.Locale.ROOT,
                    "ms=%.3f dir[%s]=%.3fms ai=%.3fms units=%d routePlans=%d nav=%d scans=%d graphReady=%s",
                    totalMs, dirTag, dirMs, Math.max(0.0, totalMs - dirMs),
                    list.size(), routePlansThisTick, navCallsThisTick, targetScansThisTick, SupplyConvoyManager.isRoadGraphCacheReady());
            if (totalMs >= maxTickMsSinceReset) {
                maxTickMsSinceReset = totalMs;
                lastTickBreakdown = "max=" + curBreakdown;
            }
            if (totalMs > 2.8) {
                LOGGER.warn("[StarfallWarfrontAI] Slow tick #{} {}", tickCounter, curBreakdown);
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
        double[] stage = SupplyConvoyManager.resolveSafeHqRoadStaging(data, barracks, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, false);
        String dropTarget = resolveFriendlyShuttleStagingTargetId(data, ws);
        String advanceTarget = resolveFriendlyInfantryAdvanceTargetId(data, ws, dropTarget);
        int n = 0;
        if (!"hq".equals(dropTarget)) {
            StructureRegistry.StructureEntry tOp = reg.get(dropTarget);
            double targetDist = tOp != null
                    ? Math.hypot((tOp.minX() + tOp.maxX()) * 0.5 - stage[0], (tOp.minZ() + tOp.maxZ()) * 0.5 - stage[2])
                    : 0.0;
            if (targetDist > 65.0) {
                if (ws.countAliveShuttleVehicles(WarfrontStore.Faction.FRIENDLY) >= MAX_FRIENDLY_SHUTTLES) {
                    // Retry in 5s instead of spawning foot soldiers to walk 1,200m
                    ws.setFriendlyWaveCooldownTicks(100);
                    return;
                }
                // Two-leg mechanized advance: APC drops troops at forward side of dropTarget,
                // then dismounted infantry march on foot toward advanceTarget (opposing enemy outpost).
                String vehId = pickFriendlyShuttleEntityId(bTier);
                String apcId = spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.FRIENDLY, vehId, roles,
                        stage[0], stage[1], stage[2], "hq", dropTarget, advanceTarget, false);
                if (apcId != null) n = Math.min(4, roles.size());
            }
        }
        if (n == 0) {
            String footTarget = (!"hq".equals(dropTarget) && advanceTarget != null && !advanceTarget.isBlank())
                    ? advanceTarget : dropTarget;
            n = spawnFriendlySquad(ow, data, roles, stage[0], stage[1], stage[2], footTarget, false);
        }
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
    /**
     * Dispatches 1..2 off-screen enemy shuttles so 5-6 role squads (Heat Lv3 mortar/breacher, T4/T5 garrisons)
     * never silently drop trailing specialist roles due to the 4-passenger APC seat cap.
     */
    private static int spawnEnemyRolesInShuttles(
            ServerLevel ow, CampaignSavedData data, List<String> roles,
            HighwaySpawnPoint sp, boolean armored, String dropStopId,
            boolean isBloodMoon, boolean passengersAreGarrison, String garrisonOutpostId
    ) {
        if (roles == null || roles.isEmpty()) return 0;
        WarfrontStore ws = data.getWarfrontStore();
        int availShuttles = Math.max(0, MAX_ENEMY_SHUTTLES - ws.countAliveShuttleVehicles(WarfrontStore.Faction.ENEMY));
        if (availShuttles <= 0) return 0;

        // Prioritize siege/anti-armor specialists so even a single-shuttle cap keeps mortar/breacher/at
        List<String> ordered = new ArrayList<>(roles);
        ordered.sort((a, b) -> Integer.compare(enemyRoleDispatchPriority(b), enemyRoleDispatchPriority(a)));

        int maxEnemyUnits = StarfallConfig.get().warfront().maxActiveEnemyUnits();
        int remainingCap = Math.max(0, maxEnemyUnits - ws.countAliveEnemyRegularUnits());
        if (remainingCap <= 0) return 0;

        int totalSent = 0;
        int offset = 0;
        int shuttleIdx = 0;
        while (offset < ordered.size() && shuttleIdx < availShuttles && remainingCap > 0) {
            int end = Math.min(ordered.size(), offset + Math.min(4, remainingCap));
            List<String> batch = ordered.subList(offset, end);
            double sx = sp.x();
            double sy = sp.y();
            double sz = sp.z();
            if (shuttleIdx > 0) {
                double hRad = Math.toRadians(sp.headingYaw());
                double backX = Math.sin(hRad);
                double backZ = -Math.cos(hRad);
                // Heading fwd = (-sin(yaw), cos(yaw)), right = (cos(yaw), sin(yaw))
                double rightX = Math.cos(hRad);
                double rightZ = Math.sin(hRad);
                double[][] cands = {
                        {rightX * 6.5 * shuttleIdx, rightZ * 6.5 * shuttleIdx},
                        {-rightX * 6.5 * shuttleIdx, -rightZ * 6.5 * shuttleIdx},
                        {backX * 9.0 * shuttleIdx, backZ * 9.0 * shuttleIdx}
                };
                boolean placedOffscreen = false;
                for (double[] c : cands) {
                    double[] safe = clampOffsetToWalkableFloor(ow, sp.x(), sp.y(), sp.z(), c[0], c[1]);
                    if (Math.hypot(safe[0] - sp.x(), safe[2] - sp.z()) < 4.0) continue;
                    if (minAlivePlayerDistXZ(ow, safe[0], safe[2]) >= 154.0) {
                        sx = safe[0];
                        sy = safe[1];
                        sz = safe[2];
                        placedOffscreen = true;
                        break;
                    }
                }
                if (!placedOffscreen) {
                    if (sp.offscreenValid() && minAlivePlayerDistXZ(ow, sp.x(), sp.z()) >= 154.0) {
                        sx = sp.x();
                        sy = sp.y();
                        sz = sp.z();
                    } else {
                        break;
                    }
                }
            }
            String apcId = spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.ENEMY,
                    pickEnemyShuttleEntityId(armored), batch,
                    sx, sy, sz, sp.headingYaw(),
                    sp.originStopId(), dropStopId, "", isBloodMoon, passengersAreGarrison, garrisonOutpostId);
            if (apcId == null) break;
            totalSent += batch.size();
            remainingCap -= batch.size();
            offset = end;
            shuttleIdx++;
        }
        return totalSent;
    }

    private static int enemyRoleDispatchPriority(String roleId) {
        if (roleId == null) return 0;
        return switch (roleId) {
            case "mortar" -> 5;
            case "breacher" -> 4;
            case "at" -> 3;
            case "marksman" -> 2;
            case "heavy" -> 1;
            default -> 0;
        };
    }

    static void stepEnemyOutpostGarrisons(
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
            double cx = (op.minX() + op.maxX()) * 0.5 + 0.5;
            double cz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;

            double nearestPlayerDistSq = Double.MAX_VALUE;
            for (ServerPlayer sp : players) {
                if (!isOverworldObserver(sp, ow)) continue;
                double d2 = (sp.getX() - cx) * (sp.getX() - cx) + (sp.getZ() - cz) * (sp.getZ() - cz);
                if (d2 < nearestPlayerDistSq) nearestPlayerDistSq = d2;
            }
            double nearestApproachDistSq = nearestPlayerDistSq;
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!u.alive || u.faction != WarfrontStore.Faction.FRIENDLY) continue;
                double d2 = (u.x - cx) * (u.x - cx) + (u.z - cz) * (u.z - cz);
                if (d2 < nearestApproachDistSq) nearestApproachDistSq = d2;
            }

            // H1: If a never-materialized standing garrison is stuck invisible beside a teleported player (<=72m),
            // recycle it so a real off-screen reinforcement APC can roll in instead of deadlocking capture!
            if (nearestPlayerDistSq <= 72.0 * 72.0) {
                boolean recycledInvisible = false;
                for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                    if (u.alive && u.isGarrison && st.outpostId.equals(u.laneKey)
                            && u.virtualized && (u.entityUuid == null || u.entityUuid.isBlank())
                            && (u.ridingVehicleId == null || u.ridingVehicleId.isBlank())
                            && u.hp >= u.maxHp - 0.5f
                            && Math.hypot(u.x - cx, u.z - cz) <= 32.0) {
                        cleanupUnitCaches(u.id, null);
                        ws.removeUnit(u.id);
                        evictSquadCachesIfEmpty(ws, u.squadId);
                        recycledInvisible = true;
                    }
                }
                if (recycledInvisible) data.setDirty();
            }

            int aliveGar = ws.countAliveGarrisonForOutpost(st.outpostId);
            if (aliveGar == 0) {
                if (nearestApproachDistSq <= 210.0 * 210.0
                        && now >= st.garrisonCooldownUntilGameTime
                        && ws.countAliveEnemyRegularUnits() < cfg.maxActiveEnemyUnits() - 2) {
                    List<String> roles = WarfrontDirectorLogic.selectGarrisonRolesForTier(st.tier);
                    if (nearestPlayerDistSq > 176.0 * 176.0) {
                        // Off-screen pre-staging (>154m + 22m ring radius): keep virtualized garrison ready before player sees the outpost
                        spawnEnemySquad(ow, data, roles, cx, op.originY() + 1.0, cz, st.outpostId, st.outpostId, false, false, true, false);
                    } else if (ws.countAliveShuttleVehicles(WarfrontStore.Faction.ENEMY) < MAX_ENEMY_SHUTTLES) {
                        // Player is already within visual range: dispatch reinforcement APC(s) from off-screen highway!
                        HighwaySpawnPoint sp = resolveOffscreenEnemyHighwaySpawn(ow, data, op, cx, cz);
                        if (sp.offscreenValid()) {
                            int sent = spawnEnemyRolesInShuttles(ow, data, roles, sp, st.tier >= 3,
                                    st.outpostId, false, true, st.outpostId);
                            if (sent > 0) {
                                st.garrisonCooldownUntilGameTime = now + 1200L;
                                data.setDirty();
                            } else {
                                st.garrisonCooldownUntilGameTime = now + 100L;
                            }
                        } else {
                            st.garrisonCooldownUntilGameTime = now + 100L;
                        }
                    }
                }
            } else if (nearestApproachDistSq > 260.0 * 260.0) {
                // Recycle unengaged full-HP garrison cleanly when everyone leaves (no cooldown triggered)
                boolean anyDamaged = false;
                for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                    if (u.alive && u.isGarrison && st.outpostId.equals(u.laneKey) && u.hp < u.maxHp - 0.5f) {
                        anyDamaged = true;
                        break;
                    }
                }
                if (!anyDamaged) {
                    Set<String> maybeEmptyShuttles = new java.util.HashSet<>();
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.alive && u.isGarrison && st.outpostId.equals(u.laneKey)) {
                            if (u.ridingVehicleId != null && !u.ridingVehicleId.isBlank()) {
                                maybeEmptyShuttles.add(u.ridingVehicleId);
                            }
                            discardUnitEntity(ow, ws, u);
                            ws.removeUnit(u.id);
                            evictSquadCachesIfEmpty(ws, u.squadId);
                        }
                    }
                    for (String apcId : maybeEmptyShuttles) {
                        WarfrontStore.SquadUnitRecord apc = ws.getUnit(apcId);
                        if (apc != null && apc.alive && apc.isShuttleApc && countRidingPassengers(ws, apc.id) == 0) {
                            if (minAlivePlayerDistXZ(ow, apc.x, apc.z) <= 160.0) {
                                if (!apc.shuttleReturning) {
                                    apc.shuttleReturning = true;
                                    apc.targetOutpostId = (apc.originStopId != null && !apc.originStopId.isBlank()) ? apc.originStopId : "hq";
                                    apc.patrolPeerOutpostId = "";
                                    apc.shuttleAgeTicks = 0;
                                    ENEMY_SHUTTLE_RETREAT_GOAL.remove(apc.id);
                                    UNIT_ROUTE_CACHE.remove(apc.id);
                                    UNIT_WP_IDX.remove(apc.id);
                                    UNIT_ROUTE_GEN.remove(apc.id);
                                    VEHICLE_YIELDING_IDS.remove(apc.id);
                                    Entity apcEnt = findEntity(ow, apc.entityUuid);
                                    if (apcEnt != null) updateShuttleDisplayName(ws, apcEnt, apc);
                                }
                            } else {
                                recycleShuttle(ow, ws, apc);
                            }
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

        double fcx = (fOp.minX() + fOp.maxX()) * 0.5 + 0.5;
        double fcz = (fOp.minZ() + fOp.maxZ()) * 0.5 + 0.5;
        HighwaySpawnPoint sp = resolveOffscreenEnemyHighwaySpawn(ow, data, eOp, fcx, fcz);
        List<String> roles = List.of("rifleman", "rifleman", "heavy", "rifleman");
        boolean hasAlivePlayers = false;
        for (ServerPlayer pl : srv.getPlayerList().getPlayers()) {
            if (isOverworldObserver(pl, ow)) {
                hasAlivePlayers = true;
                break;
            }
        }
        int spawned = 0;
        if (hasAlivePlayers && !sp.offscreenValid()) {
            ws.setDaytimeSkirmishCooldownTicks(100);
            return;
        }
        if (ws.countAliveShuttleVehicles(WarfrontStore.Faction.ENEMY) < MAX_ENEMY_SHUTTLES) {
            // Leave patrolPeerOutpostId empty so enemy skirmish squads stay and fight inside contestRadius
            spawned = spawnEnemyRolesInShuttles(ow, data, roles, sp, false,
                    pair.friendlyOutpostId(), false, false, "");
        } else if (hasAlivePlayers) {
            // Retry shortly for an enemy shuttle slot instead of popping foot soldiers near players
            ws.setDaytimeSkirmishCooldownTicks(100);
            return;
        }
        if (spawned == 0 && (!hasAlivePlayers || minAlivePlayerDistXZ(ow, sp.x(), sp.z()) >= 180.0)) {
            spawned = spawnEnemySquad(ow, data, roles, sp.x(), sp.y(), sp.z(),
                    pair.friendlyOutpostId(), sp.originStopId(), false, false, false, !hasAlivePlayers);
        }
        if (spawned > 0) {
            ws.setDaytimeSkirmishCooldownTicks(1600); // 80s daytime cadence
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
        double fcx = opF != null ? (opF.minX() + opF.maxX()) * 0.5 + 0.5 : hqX;
        double fcz = opF != null ? (opF.minZ() + opF.maxZ()) * 0.5 + 0.5 : hqZ;
        HighwaySpawnPoint sp = resolveOffscreenEnemyHighwaySpawn(ow, data, opE, fcx, fcz);
        boolean hasAlivePlayers = false;
        for (ServerPlayer pl : srv.getPlayerList().getPlayers()) {
            if (isOverworldObserver(pl, ow)) {
                hasAlivePlayers = true;
                break;
            }
        }
        if (hasAlivePlayers && !sp.offscreenValid()) {
            ws.setNightSurgeCooldownTicks(100);
            return;
        }
        boolean bmActive = ws.getWeather().bloodMoonActive;
        int sent = 0;
        if (ws.countAliveShuttleVehicles(WarfrontStore.Faction.ENEMY) < MAX_ENEMY_SHUTTLES) {
            // Leave patrolPeerOutpostId empty so enemy night-surge squads stay and contest/capture target outpost
            sent = spawnEnemyRolesInShuttles(ow, data, roles, sp, heatLv >= 2,
                    targetFriendly, bmActive, false, "");
        } else if (hasAlivePlayers) {
            ws.setNightSurgeCooldownTicks(100);
            return;
        } else if (minAlivePlayerDistXZ(ow, sp.x(), sp.z()) >= 180.0) {
            sent = spawnEnemySquad(ow, data, roles, sp.x(), sp.y(), sp.z(), targetFriendly, sp.originStopId(), bmActive, false, false, false);
        }
        if (sent <= 0) {
            ws.setNightSurgeCooldownTicks(100);
            return;
        }

        if (heatLv >= 3 && ow.random.nextDouble() < cfg.nightSurgeArmorBonusChance()
                && (!hasAlivePlayers || sp.offscreenValid())) {
            double hRad = Math.toRadians(sp.headingYaw());
            double rightX = Math.cos(hRad);
            double rightZ = Math.sin(hRad);
            double backX = Math.sin(hRad);
            double backZ = -Math.cos(hRad);
            double[][] vehCands = {
                    {rightX * 3.0, rightZ * 3.0},
                    {-rightX * 3.0, -rightZ * 3.0},
                    {backX * 6.0, backZ * 6.0}
            };
            double[] safeVeh = null;
            for (double[] c : vehCands) {
                double[] cand = clampOffsetToWalkableFloor(ow, sp.x(), sp.y(), sp.z(), c[0], c[1]);
                if (Math.hypot(cand[0] - sp.x(), cand[2] - sp.z()) < 2.5) continue;
                if (!hasAlivePlayers || minAlivePlayerDistXZ(ow, cand[0], cand[2]) >= 154.0) {
                    safeVeh = cand;
                    break;
                }
            }
            if (safeVeh != null) {
                spawnEnemyVehicle(ow, data, "superbwarfare:sodayo_pick_up_hmg",
                        safeVeh[0], safeVeh[1], safeVeh[2], false, false, bmActive, sp.originStopId(), targetFriendly);
            }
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
            if (!u.alive || !u.virtualized || u.isShuttleApc) continue;
            if (u.ridingVehicleId != null && !u.ridingVehicleId.isBlank()) continue;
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
                        if (e.isShuttleApc) dismountShuttlePassengers(ow, data, e, true);
                        e.alive = false;
                        cleanupUnitCaches(e.id, e.entityUuid);
                        ws.removeUnit(e.id);
                        evictSquadCachesIfEmpty(ws, e.squadId);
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
                        if (f.isShuttleApc) dismountShuttlePassengers(ow, data, f, true);
                        f.alive = false;
                        cleanupUnitCaches(f.id, f.entityUuid);
                        ws.removeUnit(f.id);
                        evictSquadCachesIfEmpty(ws, f.squadId);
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
        if (u.ridingVehicleId != null && !u.ridingVehicleId.isBlank()) return;
        WarfrontStore ws = data.getWarfrontStore();
        // Combat units hold when opposing virtualized unit is within 22m clash range; shuttles drive straight through
        if (!u.isShuttleApc) {
            for (WarfrontStore.SquadUnitRecord other : ws.allUnits()) {
                if (!other.alive || !other.virtualized || other.faction == u.faction || other.isShuttleApc) continue;
                if (other.ridingVehicleId != null && !other.ridingVehicleId.isBlank()) continue;
                double d2 = (other.x - u.x) * (other.x - u.x) + (other.z - u.z) * (other.z - u.z);
                if (d2 <= 22.0 * 22.0) return;
            }
        }
        Vec3 goal = resolveObjectivePos(ow, data, u);
        if (goal == null) return;
        List<double[]> route = u.isVehicle ? getOrBuildUnitRoute(ow, data, u, goal) : getOrBuildSquadRoute(ow, data, u, goal);
        if (route.isEmpty()) return;
        int prevWpIdx = Math.min(Math.max(0, UNIT_WP_IDX.getOrDefault(u.id, 0)), route.size() - 1);
        int wpIdx = advanceWaypointIndexLookahead(route, prevWpIdx, u.x, u.z, 4.5);
        UNIT_WP_IDX.put(u.id, wpIdx);
        double[] wp = route.get(wpIdx);
        double tx = wp[0];
        double ty = wp[1];
        double tz = wp[2];
        if (!u.isVehicle) {
            double[] nextWp = (wpIdx + 1 < route.size()) ? route.get(wpIdx + 1) : wp;
            double[] off = computeFormationOffsetXZ(u.slotIndex, nextWp[0] - wp[0], nextWp[2] - wp[2]);
            double[] safe = clampOffsetToWalkableFloor(ow, wp[0], wp[1], wp[2], off[0], off[1]);
            tx = safe[0];
            ty = safe[1];
            tz = safe[2];
        }
        double dx = tx - u.x;
        double dz = tz - u.z;
        double dist = Math.hypot(dx, dz);
        if (dist <= 4.0) {
            if (wpIdx < route.size() - 1) {
                UNIT_WP_IDX.put(u.id, wpIdx + 1);
            } else if (!u.isVehicle && u.patrolPeerOutpostId != null && !u.patrolPeerOutpostId.isBlank()) {
                flipSquadPatrolLeg(ws, u.squadId);
            }
            return;
        }
        double vSpd = u.isVehicle ? (u.isShuttleApc ? SHUTTLE_VIRTUAL_SPEED : SPEARHEAD_VIRTUAL_SPEED) : 0.20;
        double step = Math.min(dist, vSpd * stride);
        u.x += (dx / dist) * step;
        u.z += (dz / dist) * step;
        if (ow != null && ow.areEntitiesLoaded(ChunkPos.asLong(BlockPos.containing(u.x, ty, u.z)))) {
            u.y = resolveWalkableGroundY(ow, Mth.floor(u.x), Mth.floor(u.z), Mth.floor(ty));
        } else {
            u.y = ty;
        }
        u.headingYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
    }

    private static void stepVehicleCombat(ServerLevel ow, CampaignSavedData data, Entity ent, WarfrontStore.SquadUnitRecord u) {
        if (u.fireCooldown > 0) return;
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        double range = u.isAirborne ? 58.0 : 44.0;
        double fogMult = WeatherAndBloodMoonService.getEffectiveDetectRangeMultiplier(ow, data, null);
        double effRange = range * fogMult;
        WarfrontStore ws = data.getWarfrontStore();
        AABB box = ent.getBoundingBox().inflate(effRange);
        Entity best = null;
        double bestScore = Double.MAX_VALUE;
        for (Entity cand : ow.getEntities(ent, box, e -> e.isAlive() && (e instanceof LivingEntity || e instanceof VehicleEntity))) {
            if (!isValidOpponent(cand, friendly)) continue;
            if (cand instanceof VehicleEntity ve && ve.isWreck()) continue;
            double d2 = cand.distanceToSqr(ent);
            if (d2 > effRange * effRange) continue;
            double d = Math.sqrt(d2);
            boolean isEmptyReturningShuttle = false;
            if (cand instanceof VehicleEntity && isWarfrontEntity(cand)) {
                String candUid = extractUnitId(cand);
                WarfrontStore.SquadUnitRecord candRec = candUid != null ? ws.getUnit(candUid) : null;
                if (candRec != null && candRec.isShuttleApc && candRec.shuttleReturning && countRidingPassengers(ws, candRec.id) == 0) {
                    isEmptyReturningShuttle = true;
                }
            }
            double score = d + (isEmptyReturningShuttle ? 2000.0 : (cand instanceof VehicleEntity ? 200.0 : 0.0));
            if (score >= bestScore) continue;
            if (!hasCleanLineOfSight(ow, ent, cand, false, 3.6f)) continue;
            bestScore = score;
            best = cand;
        }
        if (best != null) {
            SQUAD_FOCUS_TARGET.put(u.squadId, best.getUUID().toString());
            SQUAD_FOCUS_TICK.put(u.squadId, ow.getGameTime());
            float dmg = u.isAirborne ? 4.5f : (u.entityType.contains("bmp_2") ? 7.5f : 5.0f);
            boolean fired = CompanionAiService.fireTaCZBulletFaction(
                    ow, ent, best,
                    "tacz:m249", "tacz:556x45",
                    dmg, 3.6f, 2.2f,
                    effRange, false, false, 0.0, 0.0f, friendly
            );
            u.fireCooldown = fired ? (u.isAirborne ? 10 : 12) : 14;
            maybeAnnounceClash(ow.getServer(), ow, u.targetOutpostId, (int) Math.floor(ent.getX()), (int) Math.floor(ent.getZ()));
        } else {
            u.fireCooldown = 12;
        }
    }

    private static boolean hasCleanLineOfSight(ServerLevel ow, Entity shooter, Entity target) {
        return hasCleanLineOfSight(ow, shooter, target, false, 3.2f);
    }

    private static boolean hasCleanLineOfSight(ServerLevel ow, Entity shooter, Entity target, boolean isAntiTank, float bulletSpeed) {
        return !Double.isNaN(CompanionAiService.resolveCleanBallisticAimY(ow, shooter, target, isAntiTank, bulletSpeed));
    }

    private static void stepInfantryUnit(
            ServerLevel ow, CampaignSavedData data, Mob mob,
            WarfrontStore.SquadUnitRecord u, WarfrontConfig cfg, int tickCounter, int stride
    ) {
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        if (mob.isInWall()) {
            recoverMobFromWall(ow, data, mob, u);
        }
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
            if (r == null) return;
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
            if (er == null) return;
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

        // Mortar warning telegraph -> red warning ring + controlled siege blast
        if (!friendly && u.mortarWarningActive) {
            u.mortarWarningTicks -= stride;
            DustParticleOptions redDust = new DustParticleOptions(new Vector3f(1.0f, 0.15f, 0.1f), 1.6f);
            for (int k = 0; k < 8; k++) {
                double ang = (Math.PI * 2.0 * k) / 8.0;
                ow.sendParticles(redDust,
                        u.mortarTargetX + Math.cos(ang) * 1.8, u.mortarTargetY + 0.25, u.mortarTargetZ + Math.sin(ang) * 1.8,
                        1, 0.05, 0.05, 0.05, 0.0);
            }
            ow.sendParticles(ParticleTypes.CAMPFIRE_COSY_SMOKE, u.mortarTargetX, u.mortarTargetY + 0.4, u.mortarTargetZ, 1, 0.25, 0.1, 0.25, 0.01);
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

        // Combat scanning with squad focus-fire cache (parabolic ballistic LOS + elevation anti-lock!)
        boolean isMortar = !friendly && "mortar".equals(u.roleId);
        Entity target = findTargetForUnit(ow, mob, u, engageRange, tickCounter, isAt, bulletSpd, isMortar);
        boolean hasLos = target != null && hasCleanLineOfSight(ow, mob, target, isAt, bulletSpd);
        if (target != null && isMortar && !u.mortarWarningActive && u.auxCooldown <= 0) {
            double mDist = Math.sqrt(mob.distanceToSqr(target));
            if (mDist >= 32.0 && mDist <= engageRange) {
                mob.getLookControl().setLookAt(target, 30.0f, 30.0f);
                u.auxCooldown = cfg.mortarFireIntervalTicks();
                u.mortarWarningActive = true;
                u.mortarWarningTicks = cfg.mortarWarningTicks();
                u.mortarTargetX = target.getX();
                u.mortarTargetY = target.getY();
                u.mortarTargetZ = target.getZ();
                ow.playSound(null, mob.blockPosition(), SoundEvents.FIREWORK_ROCKET_LAUNCH, SoundSource.HOSTILE, 0.9f, 0.6f);
                maybeAnnounceClash(ow.getServer(), ow, u.targetOutpostId, (int) Math.floor(mob.getX()), (int) Math.floor(mob.getZ()));
                if (!hasLos) {
                    return;
                }
            }
        }
        if (target != null && hasLos) {
            UNIT_NO_LOS_PURSUIT_TICKS.remove(u.id);
            mob.getLookControl().setLookAt(target, 30.0f, 30.0f);
            double dist = Math.sqrt(mob.distanceToSqr(target));
            maybeAnnounceClash(ow.getServer(), ow, u.targetOutpostId, (int) Math.floor(mob.getX()), (int) Math.floor(mob.getZ()));

            // Retreat / flank / reload micro-navigation (throttled & clamped outside all outpost keepouts)
            if (u.reloadTicks > 0) {
                double dx = target.getX() - mob.getX();
                double dz = target.getZ() - mob.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                double side = (u.slotIndex & 1) == 0 ? 1.0 : -1.0;
                double[] safe = clampCombatTargetOutsideOutposts(data,
                        mob.getX() + (-dz / len) * side * 2.5, mob.getZ() + (dx / len) * side * 2.5);
                moveMobThrottled(ow, mob, u, safe[0], mob.getY(), safe[1], moveSpeed * 0.9, tickCounter, false);
            } else if (u.hp < u.maxHp * 0.35f && !isAt && !"breacher".equals(u.roleId)) {
                double dx = mob.getX() - target.getX();
                double dz = mob.getZ() - target.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                double[] safe = clampCombatTargetOutsideOutposts(data,
                        mob.getX() + (dx / len) * 6.0, mob.getZ() + (dz / len) * 6.0);
                moveMobThrottled(ow, mob, u, safe[0], mob.getY(), safe[1], moveSpeed * 1.15, tickCounter, false);
            } else if ("breacher".equals(u.roleId) && !friendly && dist <= 8.0 && u.auxCooldown <= 0) {
                u.auxCooldown = 140;
                WeatherAndBloodMoonService.applyControlledSiegeBlast(
                        ow, data, target.position(), 3.8, cfg.breacherChargeDamage(), true, "敵軍破障工兵"
                );
            } else if (dist < minPrefRange && (isMarksman || isAt || isMortar)) {
                double dx = mob.getX() - target.getX();
                double dz = mob.getZ() - target.getZ();
                double len = Math.max(0.1, Math.hypot(dx, dz));
                double[] safe = clampCombatTargetOutsideOutposts(data,
                        mob.getX() + (dx / len) * 7.0, mob.getZ() + (dz / len) * 7.0);
                moveMobThrottled(ow, mob, u, safe[0], mob.getY(), safe[1], moveSpeed * 1.1, tickCounter, false);
            } else if (dist > engageRange * 0.92) {
                double[] safe = clampCombatTargetOutsideOutposts(data, target.getX(), target.getZ());
                double sy = resolveWalkableGroundY(ow, Mth.floor(safe[0]), Mth.floor(safe[1]), Mth.floor(mob.getY()));
                moveMobThrottled(ow, mob, u, safe[0], sy, safe[1], moveSpeed * 1.1, tickCounter, false);
            } else {
                // Hold firing stance cleanly instead of circle-strafing around the target
                mob.getNavigation().stop();
                UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
            }

            double maxDirectFireRange = isMortar ? Math.min(28.0, engageRange) : engageRange;
            if (u.reloadTicks <= 0 && u.fireCooldown <= 0 && dist <= maxDirectFireRange) {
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
                    String curFocus = SQUAD_FOCUS_TARGET.get(u.squadId);
                    if (curFocus != null && curFocus.equals(target.getUUID().toString())) {
                        SQUAD_FOCUS_TARGET.remove(u.squadId);
                    }
                    u.fireCooldown = Math.max(6, fireInterval);
                }
            }
            return;
        } else if (target != null) {
            double dist = Math.sqrt(mob.distanceToSqr(target));
            double dy = Math.abs(target.getY() - mob.getY());
            if (dy <= 3.5 && dist <= NON_LOS_PURSUIT_RANGE) {
                int pTicks = UNIT_NO_LOS_PURSUIT_TICKS.getOrDefault(u.id, 0) + stride;
                if (pTicks <= 60) {
                    UNIT_NO_LOS_PURSUIT_TICKS.put(u.id, pTicks);
                    // Bounded same-elevation pursuit at mob.getY() (never target.getY()!)
                    mob.getLookControl().setLookAt(target, 30.0f, 30.0f);
                    double dx = target.getX() - mob.getX();
                    double dz = target.getZ() - mob.getZ();
                    double len = Math.max(0.1, Math.hypot(dx, dz));
                    double side = (u.slotIndex & 1) == 0 ? 1.0 : -1.0;
                    double[] safe = clampCombatTargetOutsideOutposts(data,
                            target.getX() + (-dz / len) * side * 2.5, target.getZ() + (dx / len) * side * 2.5);
                    double safeY = resolveWalkableGroundY(ow, Mth.floor(safe[0]), Mth.floor(safe[1]), Mth.floor(mob.getY()));
                    moveMobThrottled(ow, mob, u, safe[0], safeY, safe[1], moveSpeed * 1.05, tickCounter, false);
                    return;
                }
                // 3s timeout without acquiring LOS -> temporarily ignore target & resume highway march
                UNIT_NO_LOS_PURSUIT_TICKS.remove(u.id);
                markTargetTemporarilyIgnored(u.id, target.getUUID().toString(), ow.getGameTime() + 100L);
                String curFocus = SQUAD_FOCUS_TARGET.get(u.squadId);
                if (curFocus != null && curFocus.equals(target.getUUID().toString())) {
                    SQUAD_FOCUS_TARGET.remove(u.squadId);
                }
            } else {
                UNIT_NO_LOS_PURSUIT_TICKS.remove(u.id);
            }
        } else {
            UNIT_NO_LOS_PURSUIT_TICKS.remove(u.id);
        }

        // Garrisons patrol close to their outpost exterior perimeter ring (outside inner fortress keepout!)
        if (u.isGarrison) {
            StructureRegistry.StructureEntry op = data.getStructureRegistry().get(u.laneKey);
            if (op != null) {
                double cx = (op.minX() + op.maxX()) * 0.5 + 0.5;
                double cz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
                if (Math.hypot(mob.getX() - cx, mob.getZ() - cz) <= 32.0) {
                    double[] sweep = findOpposingPerimeterSweepPoint(ow, data, u, mob.getX(), mob.getZ(), op);
                    double[] rp;
                    if (sweep != null) {
                        rp = sweep;
                    } else {
                        int slot16 = Math.floorMod(Math.abs(u.squadId.hashCode() % 4) * 4 + (u.slotIndex & 3), 16);
                        double ang = (Math.PI * 2.0 * slot16) / 16.0;
                        rp = computeGarrisonRingPos(op, cx, cz, ang);
                    }
                    if (mob.distanceToSqr(rp[0], mob.getY(), rp[1]) > 6.25) {
                        moveMobThrottled(ow, mob, u, rp[0], op.originY() + 1.0, rp[1], moveSpeed, tickCounter, false);
                    } else {
                        mob.getNavigation().stop();
                        UNIT_LAST_POS.put(u.id, new double[]{mob.getX(), mob.getZ()});
                        UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
                    }
                    return;
                }
                // Garrison reinforcement APC dismounted mid-highway: march along the road first!
            } else {
                return;
            }
        }

        // Non-garrison units already inside 32m of their target outpost sweep around the perimeter
        // even while the road-graph route is empty or asynchronously rebuilding.
        StructureRegistry.StructureEntry opTarget = (u.targetOutpostId != null && !u.targetOutpostId.isBlank() && !"hq".equals(u.targetOutpostId))
                ? data.getStructureRegistry().get(u.targetOutpostId) : null;
        boolean isOutpostTarget = opTarget != null && (opTarget.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                || opTarget.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY);
        double distOpCenter = isOutpostTarget
                ? Math.hypot((opTarget.minX() + opTarget.maxX()) * 0.5 + 0.5 - mob.getX(), (opTarget.minZ() + opTarget.maxZ()) * 0.5 + 0.5 - mob.getZ())
                : Double.MAX_VALUE;
        boolean noPatrolPeer = u.patrolPeerOutpostId == null || u.patrolPeerOutpostId.isBlank();
        boolean nearOutpostHold = noPatrolPeer && isOutpostTarget && distOpCenter <= 32.0;
        if (nearOutpostHold) {
            int slot16 = Math.floorMod(Math.abs(u.squadId.hashCode() % 4) * 4 + (u.slotIndex & 3), 16);
            double ang = (Math.PI * 2.0 * slot16) / 16.0;
            double ocx = (opTarget.minX() + opTarget.maxX()) * 0.5 + 0.5;
            double ocz = (opTarget.minZ() + opTarget.maxZ()) * 0.5 + 0.5;
            double[] sweep = findOpposingPerimeterSweepPoint(ow, data, u, mob.getX(), mob.getZ(), opTarget);
            double[] rp = sweep != null ? sweep : computeGarrisonRingPos(opTarget, ocx, ocz, ang);
            if (mob.distanceToSqr(rp[0], mob.getY(), rp[1]) > 4.0) {
                moveMobThrottled(ow, mob, u, rp[0], opTarget.originY() + 1.0, rp[1], moveSpeed * 0.85, tickCounter, false);
            } else {
                mob.getNavigation().stop();
                UNIT_LAST_POS.put(u.id, new double[]{mob.getX(), mob.getZ()});
                UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
            }
            return;
        }

        // Advance along cached road-graph polyline with Lookahead Carrot (~22m ahead) & 2D formation offset
        Vec3 goal = resolveObjectivePos(data, u);
        if (goal == null) return;
        List<double[]> route = getOrBuildSquadRoute(ow, data, u, goal);
        if (route.isEmpty()) {
            // Keep existing navigation path moving smoothly while async rebuild runs; step incrementally on walkable ground
            if (mob instanceof PathfinderMob pm && !pm.getNavigation().isDone()) {
                return;
            }
            double directD2 = mob.distanceToSqr(goal.x, mob.getY(), goal.z);
            if (directD2 <= 4.0 * 4.0) {
                mob.getNavigation().stop();
                UNIT_LAST_POS.put(u.id, new double[]{mob.getX(), mob.getZ()});
                UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
                return;
            }
            if (directD2 > 20.0 * 20.0) {
                int lastNav = UNIT_LAST_NAV_TICK.getOrDefault(u.id, -999);
                if (tickCounter < lastNav || (tickCounter - lastNav) >= 30) {
                    double d = Math.sqrt(directD2);
                    double[] safe = clampCombatTargetOutsideOutposts(data,
                            mob.getX() + ((goal.x - mob.getX()) / d) * 8.0,
                            mob.getZ() + ((goal.z - mob.getZ()) / d) * 8.0);
                    double sy = resolveWalkableGroundY(ow, Mth.floor(safe[0]), Mth.floor(safe[1]), Mth.floor(mob.getY()));
                    moveMobThrottled(ow, mob, u, safe[0], sy, safe[1], moveSpeed, tickCounter, false);
                }
                return;
            }
            double sy = resolveWalkableGroundY(ow, Mth.floor(goal.x), Mth.floor(goal.z), Mth.floor(goal.y));
            moveMobThrottled(ow, mob, u, goal.x, sy, goal.z, moveSpeed, tickCounter, false);
            return;
        }
        int prevWpIdx = Math.min(Math.max(0, UNIT_WP_IDX.getOrDefault(u.id, 0)), Math.max(0, route.size() - 1));
        double[] prevCurWp = route.get(prevWpIdx);
        if (Math.hypot(prevCurWp[0] - mob.getX(), prevCurWp[2] - mob.getZ()) > 24.0) {
            prevWpIdx = Math.max(prevWpIdx, WarfrontDirectorLogic.projectNearestForwardWaypointIndex(route, mob.getX(), mob.getZ()));
        }
        int wpIdx = advanceWaypointIndexLookahead(route, prevWpIdx, mob.getX(), mob.getZ(), 5.0);
        boolean advanced = wpIdx > prevWpIdx;
        UNIT_WP_IDX.put(u.id, wpIdx);
        double[] curWp = route.get(wpIdx);
        double distGoal = Math.hypot(curWp[0] - mob.getX(), curWp[2] - mob.getZ());
        if (wpIdx >= Math.max(0, route.size() - 1) && distGoal <= 4.5) {
            if (!noPatrolPeer) {
                flipSquadPatrolLeg(data.getWarfrontStore(), u.squadId);
            } else {
                int slot16 = Math.floorMod(Math.abs(u.squadId.hashCode() % 4) * 4 + (u.slotIndex & 3), 16);
                double ang = (Math.PI * 2.0 * slot16) / 16.0;
                double hx = curWp[0] + Math.cos(ang) * 3.2;
                double hz = curWp[2] + Math.sin(ang) * 3.2;
                double[] sweep = isOutpostTarget
                        ? findOpposingPerimeterSweepPoint(ow, data, u, mob.getX(), mob.getZ(), opTarget)
                        : null;
                if (sweep != null) {
                    hx = sweep[0];
                    hz = sweep[1];
                } else if (isOutpostTarget) {
                    boolean isCircular49 = (opTarget.maxX() - opTarget.minX()) >= 44 && (opTarget.maxZ() - opTarget.minZ()) >= 44;
                    if (isCircular49) {
                        double ocx = (opTarget.minX() + opTarget.maxX()) * 0.5 + 0.5;
                        double ocz = (opTarget.minZ() + opTarget.maxZ()) * 0.5 + 0.5;
                        double[] clamped = clampToOutpostRing(hx, hz, ocx, ocz, OUTPOST_RING_MIN_R, 22.5);
                        hx = clamped[0];
                        hz = clamped[1];
                    } else {
                        double[] pushed = pushOutsideOutpostKeepout(opTarget, hx, hz, 1.5);
                        hx = pushed[0];
                        hz = pushed[1];
                    }
                }
                if (mob.distanceToSqr(hx, mob.getY(), hz) > 4.0) {
                    double targetY = isOutpostTarget ? opTarget.originY() + 1.0 : curWp[1];
                    moveMobThrottled(ow, mob, u, hx, targetY, hz, moveSpeed * 0.85, tickCounter, false);
                } else {
                    mob.getNavigation().stop();
                    UNIT_LAST_POS.put(u.id, new double[]{mob.getX(), mob.getZ()});
                    UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
                }
            }
            return;
        }
        // Lookahead carrot (next waypoint ahead) snapped to walkable ground so PathNavigation moves smoothly
        int carrotIdx = Math.min(route.size() - 1, wpIdx + 1);
        double[] wp = route.get(carrotIdx);
        double[] nextPt = (carrotIdx + 1 < route.size()) ? route.get(carrotIdx + 1) : wp;
        double[] formOff = computeFormationOffsetXZ(u.slotIndex, nextPt[0] - curWp[0], nextPt[2] - curWp[2]);
        double offX = formOff[0];
        double offZ = formOff[1];
        // Lightweight same-faction separation repulsion (1.65m) prevents stacking on tight chokepoints
        for (WarfrontStore.SquadUnitRecord other : data.getWarfrontStore().allUnits()) {
            if (!other.alive || other.faction != u.faction || other.isVehicle || other.id.equals(u.id)) continue;
            if (other.ridingVehicleId != null && !other.ridingVehicleId.isBlank()) continue;
            double ox = mob.getX() - other.x;
            double oz = mob.getZ() - other.z;
            double od = Math.hypot(ox, oz);
            if (od > 0.05 && od < 1.65) {
                double push = (1.65 - od) * 0.9;
                offX += (ox / od) * push;
                offZ += (oz / od) * push;
            }
        }
        if (activeWarfrontTicks - UNIT_STUCK_SINCE_TICK.getOrDefault(u.id, activeWarfrontTicks) >= 24L) {
            offX = 0.0;
            offZ = 0.0; // Single-file centerline march across narrow slab bridges / chokepoints when snagged
        }
        double[] safeWp = clampOffsetToWalkableFloor(ow, wp[0], wp[1], wp[2], offX, offZ);
        moveMobThrottled(ow, mob, u, safeWp[0], safeWp[1], safeWp[2], moveSpeed, tickCounter, advanced);
    }

    private static void moveMobThrottled(
            ServerLevel ow, Mob mob, WarfrontStore.SquadUnitRecord u,
            double tx, double ty, double tz, double speed, int tickCounter, boolean forceNow
    ) {
        int lastNav = UNIT_LAST_NAV_TICK.getOrDefault(u.id, -999);
        boolean navDone = (mob instanceof PathfinderMob pm) && pm.getNavigation().isDone();
        boolean due = (navDone && (tickCounter < lastNav || (tickCounter - lastNav) >= 12))
                || tickCounter < lastNav || (tickCounter - lastNav) >= 30
                || (forceNow && (tickCounter - lastNav) >= 10);
        if (due) {
            if (mob instanceof PathfinderMob pm) {
                String reservedId = NEXT_NAV_UNIT_BY_PARITY[currentSliceParity];
                boolean isReserved = reservedId != null && reservedId.equals(u.id);
                boolean slotOpen = navCallsThisTick < MAX_NAV_CALLS_PER_TICK
                        && (reservedId == null || reservedId.isEmpty() || isReserved || navCallsThisTick < MAX_NAV_CALLS_PER_TICK - 1);
                if (slotOpen) {
                    navCallsThisTick++;
                    if (isReserved) NEXT_NAV_UNIT_BY_PARITY[currentSliceParity] = "";
                    UNIT_LAST_NAV_TICK.put(u.id, tickCounter);
                    double[] navGoal = clampNavTarget(ow, mob, tx, tz);
                    double navTx = navGoal[0];
                    double navTz = navGoal[1];
                    double snapTy = resolveWalkableGroundY(ow, Mth.floor(navTx), Mth.floor(navTz), Mth.floor(ty));
                    double navY = (snapTy - Math.floor(snapTy) >= 0.35) ? (Math.floor(snapTy) + 1.0) : snapTy;
                    boolean movedOk = pm.getNavigation().moveTo(navTx, navY, navTz, 1.15);
                    var path = pm.getNavigation().getPath();
                    double goalDist = Math.hypot(navTx - mob.getX(), navTz - mob.getZ());
                    boolean pathMakesProgress = movedOk && (goalDist <= 2.2
                            || (path != null && path.getNodeCount() > 1 && path.getEndNode() != null
                            && (path.canReach()
                            || (Math.hypot(path.getEndNode().x + 0.5 - mob.getX(), path.getEndNode().z + 0.5 - mob.getZ()) >= 1.25
                            && Math.hypot(path.getEndNode().x + 0.5 - navTx, path.getEndNode().z + 0.5 - navTz) < goalDist - 1.0))));
                    if (!pathMakesProgress) {
                        pm.getNavigation().stop();
                        double dx = navTx - mob.getX();
                        double dz = navTz - mob.getZ();
                        double d = Math.hypot(dx, dz);
                        if (d > 0.1) {
                            double step = Math.min(5.0, d);
                            double fx = mob.getX() + (dx / d) * step;
                            double fz = mob.getZ() + (dz / d) * step;
                            double fy = resolveWalkableGroundY(ow, Mth.floor(fx), Mth.floor(fz), Mth.floor(mob.getY()));
                            pm.getMoveControl().setWantedPosition(fx, fy, fz, 1.12);
                        }
                    }
                } else {
                    if (lastNav < BEST_DEF_TICK_BY_PARITY[currentSliceParity]) {
                        BEST_DEF_TICK_BY_PARITY[currentSliceParity] = lastNav;
                        BEST_DEF_ID_BY_PARITY[currentSliceParity] = u.id;
                    }
                }
            } else {
                UNIT_LAST_NAV_TICK.put(u.id, tickCounter);
                double dx = tx - mob.getX();
                double dz = tz - mob.getZ();
                double d = Math.hypot(dx, dz);
                if (d > 0.1) {
                    double step = Math.min(5.0, d);
                    double fx = mob.getX() + (dx / d) * step;
                    double fz = mob.getZ() + (dz / d) * step;
                    double fy = resolveWalkableGroundY(ow, Mth.floor(fx), Mth.floor(fz), Mth.floor(mob.getY()));
                    mob.getMoveControl().setWantedPosition(fx, fy, fz, 1.0);
                }
            }
        }
        // Clean 80-tick real-stuck recovery (re-path cleanly — NEVER jerk with mob.setPos!)
        double[] lastPos = UNIT_LAST_POS.get(u.id);
        if (lastPos == null || Math.hypot(mob.getX() - lastPos[0], mob.getZ() - lastPos[1]) > 0.35) {
            UNIT_LAST_POS.put(u.id, new double[]{mob.getX(), mob.getZ()});
            UNIT_STUCK_SINCE_TICK.put(u.id, activeWarfrontTicks);
        } else {
            long stuckSince = UNIT_STUCK_SINCE_TICK.getOrDefault(u.id, activeWarfrontTicks);
            long stuckDur = activeWarfrontTicks - stuckSince;
            double remGoal = Math.hypot(tx - mob.getX(), tz - mob.getZ());
            if (stuckDur >= 88L && remGoal > 2.5) {
                double dx = tx - mob.getX();
                double dz = tz - mob.getZ();
                double step = Math.min(1.8, remGoal);
                double fx = mob.getX() + (dx / remGoal) * step;
                double fz = mob.getZ() + (dz / remGoal) * step;
                double ly = scanLocalWalkableColumnY(ow, Mth.floor(fx), Mth.floor(fz), Mth.floor(mob.getY()), 1, 2);
                boolean nudged = false;
                if (!Double.isNaN(ly) && Math.abs(ly - mob.getY()) <= 1.05) {
                    Vec3 fromWaist = new Vec3(mob.getX(), mob.getY() + 0.9, mob.getZ());
                    Vec3 toWaist = new Vec3(fx, ly + 0.9, fz);
                    Vec3 fromEye = new Vec3(mob.getX(), mob.getY() + 1.55, mob.getZ());
                    Vec3 toEye = new Vec3(fx, ly + 1.55, fz);
                    boolean waistClear = ow.clip(new ClipContext(
                            fromWaist, toWaist, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mob
                    )).getType() == HitResult.Type.MISS;
                    boolean eyeClear = ow.clip(new ClipContext(
                            fromEye, toEye, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mob
                    )).getType() == HitResult.Type.MISS;
                    boolean boxClear = ow.noCollision(mob, mob.getBoundingBox().move(fx - mob.getX(), ly - mob.getY(), fz - mob.getZ()));
                    if (waistClear && eyeClear && boxClear) {
                        mob.moveTo(fx, ly, fz, mob.getYRot(), mob.getXRot());
                        u.x = mob.getX();
                        u.y = mob.getY();
                        u.z = mob.getZ();
                        nudged = true;
                    }
                }
                // Preserve >= 24L single-file centerline collapse if step recovery failed
                UNIT_STUCK_SINCE_TICK.put(u.id, nudged ? activeWarfrontTicks : (activeWarfrontTicks - 24L));
                UNIT_LAST_NAV_TICK.put(u.id, tickCounter);
            } else if (stuckDur >= 36L && remGoal > 2.2) {
                if (mob instanceof PathfinderMob pm) {
                    pm.getNavigation().stop();
                    double dx = tx - mob.getX();
                    double dz = tz - mob.getZ();
                    double step = Math.min(4.5, remGoal);
                    double fx = mob.getX() + (dx / remGoal) * step;
                    double fz = mob.getZ() + (dz / remGoal) * step;
                    double fy = resolveWalkableGroundY(ow, Mth.floor(fx), Mth.floor(fz), Mth.floor(mob.getY()));
                    pm.getMoveControl().setWantedPosition(fx, fy, fz, 1.2);
                    UNIT_LAST_NAV_TICK.put(u.id, tickCounter);
                }
            }
        }
    }

    private static double[] clampNavTarget(ServerLevel ow, Mob mob, double tx, double tz) {
        double navDx = tx - mob.getX();
        double navDz = tz - mob.getZ();
        double navDist = Math.hypot(navDx, navDz);
        if (navDist > 28.0) {
            CampaignSavedData curData = CampaignSavedData.get(ow);
            return clampCombatTargetOutsideOutposts(curData,
                    mob.getX() + (navDx / navDist) * 24.0,
                    mob.getZ() + (navDz / navDist) * 24.0);
        }
        return new double[]{tx, tz};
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

    private static double[] clampToOutpostRing(double x, double z, double cx, double cz, double minR, double maxR) {
        double dx = x - cx;
        double dz = z - cz;
        double d = Math.hypot(dx, dz);
        if (d < 1e-4) {
            return new double[]{cx + minR, cz};
        }
        double clampedR = Math.max(minR, Math.min(maxR, d));
        if (Math.abs(clampedR - d) <= 1e-6) {
            return new double[]{x, z};
        }
        double scale = clampedR / d;
        return new double[]{cx + dx * scale, cz + dz * scale};
    }

    private static double[] computeGarrisonRingPos(StructureRegistry.StructureEntry op, double cx, double cz, double ang) {
        double cos = Math.cos(ang);
        double sin = Math.sin(ang);
        double r = OUTPOST_RING_MIN_R + 1.0; // 19.5m default (outside r=17m wall, inside contestRadius=24m)
        if (op != null) {
            boolean isCircular49 = (op.maxX() - op.minX()) >= 44 && (op.maxZ() - op.minZ()) >= 44;
            int[] keep = OutpostLogisticsLogic.innerFortressKeepoutBox(op);
            double hx = 0.5 * (keep[2] - keep[0]) + 2.5;
            double hz = 0.5 * (keep[3] - keep[1]) + 2.5;
            double tx = Math.abs(cos) > 1e-4 ? hx / Math.abs(cos) : Double.MAX_VALUE;
            double tz = Math.abs(sin) > 1e-4 ? hz / Math.abs(sin) : Double.MAX_VALUE;
            double rayR = Math.min(tx, tz);
            r = isCircular49 ? Math.max(OUTPOST_RING_MIN_R, Math.min(OUTPOST_RING_MAX_R, rayR)) : Math.max(OUTPOST_RING_MIN_R, rayR);
        }
        return new double[]{cx + cos * r, cz + sin * r};
    }

    private static double[] clampCombatTargetOutsideOutposts(CampaignSavedData data, double x, double z) {
        if (data == null) return new double[]{x, z};
        double cx = x;
        double cz = z;
        for (StructureRegistry.StructureEntry op : data.getStructureRegistry().all()) {
            if (op.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    && op.kind() != StructureRegistry.StructureKind.OUTPOST_ENEMY) continue;
            double ocx = (op.minX() + op.maxX()) * 0.5 + 0.5;
            double ocz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
            boolean isCircular49 = (op.maxX() - op.minX()) >= 44 && (op.maxZ() - op.minZ()) >= 44;
            if (isCircular49) {
                if (Math.hypot(cx - ocx, cz - ocz) < OUTPOST_RING_MIN_R) {
                    double[] clamped = clampToOutpostRing(cx, cz, ocx, ocz, OUTPOST_RING_MIN_R, 10000.0);
                    cx = clamped[0];
                    cz = clamped[1];
                }
            } else {
                double[] pushed = pushOutsideOutpostKeepout(op, cx, cz, 1.5);
                cx = pushed[0];
                cz = pushed[1];
            }
        }
        return new double[]{cx, cz};
    }

    private static void recoverMobFromWall(ServerLevel ow, CampaignSavedData data, Mob mob, WarfrontStore.SquadUnitRecord u) {
        double[] safeXZ = clampCombatTargetOutsideOutposts(data, mob.getX(), mob.getZ());
        boolean movedXZ = Math.hypot(safeXZ[0] - mob.getX(), safeXZ[1] - mob.getZ()) > 0.25;
        double targetY;
        if (movedXZ) {
            targetY = resolveWalkableGroundY(ow, Mth.floor(safeXZ[0]), Mth.floor(safeXZ[1]), Mth.floor(mob.getY()));
            mob.teleportTo(safeXZ[0], targetY, safeXZ[1]);
        } else {
            targetY = com.starfall.bastion.building.ChunkSectionBatchWriter.findSafeLiftY(ow, mob, Mth.floor(mob.getY()) + 1);
            if (targetY <= mob.getY() + 0.05) {
                targetY = resolveWalkableGroundY(ow, Mth.floor(safeXZ[0]), Mth.floor(safeXZ[1]), Mth.floor(mob.getY()));
            }
            mob.teleportTo(mob.getX(), targetY, mob.getZ());
        }
        mob.setDeltaMovement(Vec3.ZERO);
        mob.fallDistance = 0.0f;
        u.x = mob.getX();
        u.y = mob.getY();
        u.z = mob.getZ();
    }

    private static List<double[]> getOrBuildSquadRoute(ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u, Vec3 goal) {
        SupplyConvoyManager.RoadGraphSnapshot snap = SupplyConvoyManager.getAvailableOrScheduleAsyncRoadGraphSnapshot(data);
        boolean isPatrol = !u.isVehicle && !u.isGarrison && !u.isShuttleApc
                && u.patrolPeerOutpostId != null && !u.patrolPeerOutpostId.isBlank()
                && !u.patrolPeerOutpostId.equals(u.originStopId);
        String activeTargetId = isPatrol
                ? (u.patrolReverse ? u.originStopId : u.patrolPeerOutpostId)
                : resolveEffectiveInfantryTargetId(data, data.getWarfrontStore(), u);
        String key = u.squadId + ":" + activeTargetId + (isPatrol ? (u.patrolReverse ? ":rev" : ":fwd") : "");
        Vec3 sharedGoal = resolveSquadSharedRouteGoal(data, u, activeTargetId, goal);
        CachedRoute cr = SQUAD_ROUTE_CACHE.get(u.squadId);
        if (snap == null || snap.rev() < 0) {
            if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key)) {
                syncUnitRouteGen(u, cr.generation(), cr.waypoints());
                return cr.waypoints();
            }
            return List.of();
        }
        int readyRev = snap.rev();
        if (cr != null && cr.targetKey().equals(key) && cr.roadRev() == readyRev && !cr.waypoints().isEmpty()) {
            syncUnitRouteGen(u, cr.generation(), cr.waypoints());
            return cr.waypoints();
        }
        long nowMs = System.currentTimeMillis();
        String memoKey = Mth.floor(u.x / 24.0) + "," + Mth.floor(u.y / 4.0) + "," + Mth.floor(u.z / 24.0)
                + "->" + activeTargetId + ":"
                + Mth.floor(sharedGoal.x / 8.0) + "," + Mth.floor(sharedGoal.y / 4.0) + "," + Mth.floor(sharedGoal.z / 8.0);
        CachedRoute memo = ROUTE_MEMO_CACHE.get(memoKey);
        if (memo != null && memo.roadRev() == readyRev && nowMs < memo.expiresAtMs()) {
            if (memo.waypoints().isEmpty()) {
                return List.of();
            }
            CachedRoute squadEntry = new CachedRoute(memo.generation(), key, readyRev, memo.waypoints(), memo.expiresAtMs());
            SQUAD_ROUTE_CACHE.put(u.squadId, squadEntry);
            syncUnitRouteGen(u, squadEntry.generation(), squadEntry.waypoints());
            return squadEntry.waypoints();
        }
        scheduleAsyncRoute(data, snap, memoKey, key, u.x, u.y, u.z, sharedGoal.x, sharedGoal.y, sharedGoal.z);
        if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key) && cr.roadRev() == readyRev) {
            syncUnitRouteGen(u, cr.generation(), cr.waypoints());
            return cr.waypoints();
        }
        return List.of();
    }

    private static Vec3 resolveSquadSharedRouteGoal(
            CampaignSavedData data, WarfrontStore.SquadUnitRecord u, String activeTargetId, Vec3 fallbackGoal
    ) {
        if (activeTargetId != null && !activeTargetId.isBlank() && !"hq".equals(activeTargetId)) {
            StructureRegistry.StructureEntry op = data.getStructureRegistry().get(activeTargetId);
            if (op != null) {
                double[] ref = resolveFixedReferenceXZ(data, op, u);
                double cx = (op.minX() + op.maxX()) * 0.5 + 0.5;
                double cz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
                double[] pt = WarfrontDirectorLogic.resolveFixedOutpostApproachPoint(
                        cx, op.originY() + 1.0, cz, ref[0], ref[1], true, 0, 0
                );
                return new Vec3(pt[0], pt[1], pt[2]);
            }
        }
        return fallbackGoal;
    }

    private static List<double[]> getOrBuildUnitRoute(ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u, Vec3 goal) {
        SupplyConvoyManager.RoadGraphSnapshot snap = SupplyConvoyManager.getAvailableOrScheduleAsyncRoadGraphSnapshot(data);
        String key = u.targetOutpostId + ":" + Mth.floor(goal.x / 8.0) + "," + Mth.floor(goal.y / 4.0) + "," + Mth.floor(goal.z / 8.0);
        CachedRoute cr = UNIT_ROUTE_CACHE.get(u.id);
        if (snap == null || snap.rev() < 0) {
            if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key)) {
                syncUnitRouteGen(u, cr.generation(), cr.waypoints());
                return cr.waypoints();
            }
            return List.of();
        }
        int readyRev = snap.rev();
        if (cr != null && cr.targetKey().equals(key) && cr.roadRev() == readyRev && !cr.waypoints().isEmpty()) {
            syncUnitRouteGen(u, cr.generation(), cr.waypoints());
            return cr.waypoints();
        }
        long nowMs = System.currentTimeMillis();
        String memoKey = Mth.floor(u.x / 24.0) + "," + Mth.floor(u.y / 4.0) + "," + Mth.floor(u.z / 24.0) + "->" + key;
        CachedRoute memo = ROUTE_MEMO_CACHE.get(memoKey);
        if (memo != null && memo.roadRev() == readyRev && nowMs < memo.expiresAtMs()) {
            if (memo.waypoints().isEmpty()) {
                return List.of();
            }
            UNIT_ROUTE_CACHE.put(u.id, memo);
            syncUnitRouteGen(u, memo.generation(), memo.waypoints());
            return memo.waypoints();
        }
        scheduleAsyncRoute(data, snap, memoKey, key, u.x, u.y, u.z, goal.x, goal.y, goal.z);
        if (cr != null && !cr.waypoints().isEmpty() && cr.targetKey().equals(key) && cr.roadRev() == readyRev) {
            syncUnitRouteGen(u, cr.generation(), cr.waypoints());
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
                            if (ROUTE_MEMO_CACHE.size() >= 512) {
                                ROUTE_MEMO_CACHE.entrySet().removeIf(en -> en.getValue().roadRev() != readyRev);
                                if (ROUTE_MEMO_CACHE.size() >= 512) {
                                    ROUTE_MEMO_CACHE.clear();
                                }
                            }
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

    private static void syncUnitRouteGen(WarfrontStore.SquadUnitRecord u, int gen, List<double[]> waypoints) {
        if (u == null) return;
        Integer prev = UNIT_ROUTE_GEN.put(u.id, gen);
        if (prev == null || prev != gen) {
            int nextIdx = WarfrontDirectorLogic.projectNearestForwardWaypointIndex(waypoints, u.x, u.z);
            UNIT_WP_IDX.put(u.id, nextIdx);
        }
    }

    private static boolean isTemporarilyIgnoredTarget(String unitId, String targetUuid, long nowGt) {
        if (unitId == null || targetUuid == null) return false;
        Map<String, Long> map = UNIT_IGNORED_TARGETS.get(unitId);
        if (map == null || map.isEmpty()) return false;
        Long until = map.get(targetUuid);
        if (until == null) return false;
        if (nowGt >= until) {
            map.remove(targetUuid);
            return false;
        }
        return true;
    }

    private static void markTargetTemporarilyIgnored(String unitId, String targetUuid, long untilGt) {
        if (unitId == null || targetUuid == null) return;
        Map<String, Long> map = UNIT_IGNORED_TARGETS.computeIfAbsent(unitId, k -> new ConcurrentHashMap<>());
        long nowGt = untilGt - 100L;
        map.entrySet().removeIf(en -> en.getValue() <= nowGt);
        if (map.size() >= 4) {
            String oldestKey = null;
            long oldestVal = Long.MAX_VALUE;
            for (var en : map.entrySet()) {
                if (en.getValue() < oldestVal) {
                    oldestVal = en.getValue();
                    oldestKey = en.getKey();
                }
            }
            if (oldestKey != null) map.remove(oldestKey);
        }
        map.put(targetUuid, untilGt);
    }

    private static Entity findTargetForUnit(
            ServerLevel ow, Mob mob, WarfrontStore.SquadUnitRecord u, double range, int tickCounter,
            boolean isAntiTank, float bulletSpeed
    ) {
        return findTargetForUnit(ow, mob, u, range, tickCounter, isAntiTank, bulletSpeed, false);
    }

    private static Entity findTargetForUnit(
            ServerLevel ow, Mob mob, WarfrontStore.SquadUnitRecord u, double range, int tickCounter,
            boolean isAntiTank, float bulletSpeed, boolean isMortar
    ) {
        boolean friendly = u.faction == WarfrontStore.Faction.FRIENDLY;
        long nowGt = ow.getGameTime();
        String unitCachedUuid = UNIT_FOCUS_TARGET.get(u.id);
        String cachedUuid = SQUAD_FOCUS_TARGET.get(u.squadId);
        long lastGt = SQUAD_FOCUS_TICK.getOrDefault(u.squadId, -999999L);
        WarfrontStore wsCache = CampaignSavedData.get(ow).getWarfrontStore();
        double pursuitR2 = NON_LOS_PURSUIT_RANGE * NON_LOS_PURSUIT_RANGE;
        LivingEntity recentAttacker = mob.getLastHurtByMob();
        boolean freshAttackerValid = recentAttacker != null && recentAttacker.isAlive()
                && (mob.tickCount - mob.getLastHurtByMobTimestamp()) <= 80
                && isValidOpponent(recentAttacker, friendly)
                && !isTemporarilyIgnoredTarget(u.id, recentAttacker.getUUID().toString(), nowGt)
                && recentAttacker.distanceToSqr(mob) <= 60.0 * 60.0
                && (isMortar || hasCleanLineOfSight(ow, mob, recentAttacker, isAntiTank, bulletSpeed));
        if (unitCachedUuid != null && !isTemporarilyIgnoredTarget(u.id, unitCachedUuid, nowGt)) {
            Entity uc = findEntity(ow, unitCachedUuid);
            boolean isRecentAttacker = freshAttackerValid && unitCachedUuid.equals(recentAttacker.getUUID().toString());
            double uRange = isRecentAttacker ? Math.max(60.0, range + 4.0) : (range + 4.0);
            if (uc != null && uc.isAlive() && uc.distanceToSqr(mob) <= uRange * uRange && isValidOpponent(uc, friendly)
                    && !isEmptyReturningShuttleEntity(wsCache, uc)) {
                boolean uLos = hasCleanLineOfSight(ow, mob, uc, isAntiTank, bulletSpeed);
                if (freshAttackerValid && !isRecentAttacker
                        && (!uLos || recentAttacker.distanceToSqr(mob) + 4.0 < uc.distanceToSqr(mob))) {
                    UNIT_FOCUS_TARGET.put(u.id, recentAttacker.getUUID().toString());
                    return recentAttacker;
                }
                if (isMortar || uLos || (Math.abs(uc.getY() - mob.getY()) <= 3.5 && uc.distanceToSqr(mob) <= pursuitR2)) {
                    return uc;
                }
            } else {
                UNIT_FOCUS_TARGET.remove(u.id);
            }
        }
        if (freshAttackerValid) {
            UNIT_FOCUS_TARGET.put(u.id, recentAttacker.getUUID().toString());
            UNIT_EMPTY_SCAN_TICK.remove(u.id);
            return recentAttacker;
        }
        if (cachedUuid != null && !cachedUuid.equals(unitCachedUuid) && nowGt >= lastGt && (nowGt - lastGt) < 40L
                && !isTemporarilyIgnoredTarget(u.id, cachedUuid, nowGt)) {
            Entity c = findEntity(ow, cachedUuid);
            if (c != null && c.isAlive() && c.distanceToSqr(mob) <= range * range && isValidOpponent(c, friendly)
                    && !isEmptyReturningShuttleEntity(wsCache, c)) {
                boolean cLos = hasCleanLineOfSight(ow, mob, c, isAntiTank, bulletSpeed);
                if (isMortar || cLos || (Math.abs(c.getY() - mob.getY()) <= 3.5 && c.distanceToSqr(mob) <= pursuitR2)) {
                    UNIT_FOCUS_TARGET.put(u.id, cachedUuid);
                    return c;
                }
            }
        }
        long lastEmpty = UNIT_EMPTY_SCAN_TICK.getOrDefault(u.id, -999999L);
        if (UNIT_FOCUS_TARGET.get(u.id) == null && cachedUuid == null && nowGt >= lastEmpty && (nowGt - lastEmpty) < 10L) {
            return null;
        }
        if (targetScansThisTick >= MAX_TARGET_SCANS_PER_TICK) {
            return null;
        }
        targetScansThisTick++;
        AABB box = mob.getBoundingBox().inflate(range);
        WarfrontStore ws = CampaignSavedData.get(ow).getWarfrontStore();
        Entity best = null;
        boolean bestHasLos = false;
        double bestScore = Double.MAX_VALUE;
        for (Entity e : ow.getEntities(mob, box, ent -> ent.isAlive() && (ent instanceof LivingEntity || ent instanceof VehicleEntity))) {
            if (!isValidOpponent(e, friendly)) continue;
            if (isTemporarilyIgnoredTarget(u.id, e.getUUID().toString(), nowGt)) continue;
            if (e instanceof VehicleEntity ve && ve.isWreck()) continue;
            double d = Math.sqrt(e.distanceToSqr(mob));
            boolean los = hasCleanLineOfSight(ow, mob, e, isAntiTank, bulletSpeed);
            if (!isMortar && !los && (Math.abs(e.getY() - mob.getY()) > 3.5 || d > NON_LOS_PURSUIT_RANGE)) {
                continue;
            }
            boolean isEmptyReturningShuttle = false;
            if (e instanceof VehicleEntity && isWarfrontEntity(e)) {
                String candUid = extractUnitId(e);
                WarfrontStore.SquadUnitRecord candRec = candUid != null ? ws.getUnit(candUid) : null;
                if (candRec != null && candRec.isShuttleApc && candRec.shuttleReturning && countRidingPassengers(ws, candRec.id) == 0) {
                    isEmptyReturningShuttle = true;
                }
            }
            double score = d;
            if (!los) score += 1000.0;
            if (isEmptyReturningShuttle) score += 2000.0;
            else if (e instanceof VehicleEntity) score += 200.0;
            if (score < bestScore) {
                bestScore = score;
                best = e;
                bestHasLos = los;
            }
        }
        if (best == null) {
            LivingEntity hurtBy = mob.getLastHurtByMob();
            if (hurtBy != null && hurtBy.isAlive()
                    && (mob.tickCount - mob.getLastHurtByMobTimestamp()) <= 80
                    && isValidOpponent(hurtBy, friendly)
                    && !isTemporarilyIgnoredTarget(u.id, hurtBy.getUUID().toString(), nowGt)
                    && hurtBy.distanceToSqr(mob) <= 60.0 * 60.0
                    && hasCleanLineOfSight(ow, mob, hurtBy, isAntiTank, bulletSpeed)) {
                best = hurtBy;
                bestHasLos = true;
            }
        }
        if (best != null) {
            UNIT_FOCUS_TARGET.put(u.id, best.getUUID().toString());
            UNIT_EMPTY_SCAN_TICK.remove(u.id);
            if (bestHasLos) {
                SQUAD_FOCUS_TARGET.put(u.squadId, best.getUUID().toString());
                SQUAD_FOCUS_TICK.put(u.squadId, nowGt);
            }
        } else {
            UNIT_FOCUS_TARGET.remove(u.id);
            UNIT_EMPTY_SCAN_TICK.put(u.id, nowGt);
            if (cachedUuid == null || findEntity(ow, cachedUuid) == null) {
                SQUAD_FOCUS_TARGET.remove(u.squadId);
            }
        }
        return best;
    }

    static boolean isValidOpponent(Entity e, boolean shooterIsFriendly) {
        if (e == null || BaseMerchantService.isMerchantEntity(e) || e.getTags().contains(TAG_WF_DRIVER)) return false;
        if (e instanceof Player p) {
            if (p.isSpectator() || p.isCreative()) return false;
            if (p instanceof ServerPlayer sp && sp.getServer() != null
                    && com.starfall.bastion.core.DownedAndRelicManager.isPlayerDowned(sp.getServer(), sp.getUUID())) {
                return false;
            }
        }
        if (e instanceof VehicleEntity ve && ve.isWreck()) return false;
        if (isMountedInIntactShuttle(e)) return false;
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
        if (fOp == null || fOp.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
            cachedHoldOutpostGoal = null;
            return;
        }
        // HOLD_OUTPOSTS always holds & defends the frontline friendly outpost perimeter inside contestRadius (r in [18.5, 21.5])
        double refX = hqX;
        double refZ = hqZ;
        if (eOp != null) {
            refX = (eOp.minX() + eOp.maxX()) * 0.5 + 0.5;
            refZ = (eOp.minZ() + eOp.maxZ()) * 0.5 + 0.5;
        }
        double[] ext = resolveOutpostExteriorPoint(data, fOp, refX, refZ, 20.0);
        cachedHoldOutpostGoal = new Vec3(ext[0], ext[1], ext[2]);
    }

    /**
     * Picks an off-screen (>= 168m from alive players) rear-highway retreat point for returning enemy shuttles
     * so dismounted trucks U-turn and drive away down the road instead of parking motionless at the outpost.
     */
    public static Vec3 resolveEnemyShuttleOffscreenRetreatGoal(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u
    ) {
        if (u == null || data == null) return null;
        Vec3 cached = ENEMY_SHUTTLE_RETREAT_GOAL.get(u.id);
        long nowGt = ow != null ? ow.getGameTime() : activeWarfrontTicks;
        long lastEval = ENEMY_SHUTTLE_RETREAT_EVAL_TICK.getOrDefault(u.id, -999999L);
        if (cached != null && Math.hypot(cached.x - u.x, cached.z - u.z) > 14.0
                && (minAlivePlayerDistXZ(ow, cached.x, cached.z) >= 168.0 || (nowGt >= lastEval && (nowGt - lastEval) < 20L))) {
            return cached;
        }
        ENEMY_SHUTTLE_RETREAT_EVAL_TICK.put(u.id, nowGt);
        // Compute retreat vector pointing AWAY from nearest alive non-spectator player (else away from HQ / toward Citadel)
        double ax = 0.0;
        double az = 0.0;
        boolean hasPlayer = false;
        double nearestPlayerD = Double.MAX_VALUE;
        if (ow != null && ow.getServer() != null) {
            for (ServerPlayer sp : ow.getServer().getPlayerList().getPlayers()) {
                if (!isOverworldObserver(sp, ow)) continue;
                hasPlayer = true;
                double d = Math.hypot(sp.getX() - u.x, sp.getZ() - u.z);
                if (d < nearestPlayerD) {
                    nearestPlayerD = d;
                    ax = u.x - sp.getX();
                    az = u.z - sp.getZ();
                }
            }
        }
        if (Math.hypot(ax, az) < 1e-3) {
            var cit = data.getCitadelAnchor();
            var hq = data.getHqAnchor();
            if (cit != null) {
                ax = cit.x() - u.x;
                az = cit.z() - u.z;
            } else if (hq != null) {
                ax = u.x - hq.x();
                az = u.z - hq.z();
            }
        }
        double aLen = Math.hypot(ax, az);
        if (aLen < 1e-3) {
            ax = 1.0;
            az = 0.0;
            aLen = 1.0;
        }
        ax /= aLen;
        az /= aLen;

        StructureRegistry reg = data.getStructureRegistry();
        List<StructureRegistry.StructureEntry> outposts = new ArrayList<>();
        for (StructureRegistry.StructureEntry se : reg.all()) {
            if (se.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                    || se.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                outposts.add(se);
            }
        }
        Vec3 best = null;
        double bestScore = -Double.MAX_VALUE;
        for (StructureRegistry.StructureEntry r : reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT)) {
            List<int[]> cl = r.roadCenterline();
            if (cl == null || cl.size() < 2) continue;
            for (int i = 0; i < cl.size(); i += (i + 3 >= cl.size() && i != cl.size() - 1) ? 1 : 3) {
                int[] pt = cl.get(i);
                if (pt.length < 3) continue;
                double px = pt[0] + 0.5;
                double py = pt[1] + 1.0;
                double pz = pt[2] + 0.5;
                if (SupplyConvoyManager.isInsideHqBounds(reg, px, pz)) continue;
                boolean insideOp = false;
                for (StructureRegistry.StructureEntry op : outposts) {
                    double ocx = (op.minX() + op.maxX()) * 0.5 + 0.5;
                    double ocz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
                    if (Math.hypot(px - ocx, pz - ocz) < 21.5) {
                        insideOp = true;
                        break;
                    }
                }
                if (insideOp) continue;
                double dSelf = Math.hypot(px - u.x, pz - u.z);
                if (dSelf < 80.0 || dSelf > 1400.0) continue;
                double pDist = hasPlayer ? minAlivePlayerDistXZ(ow, px, pz) : 300.0;
                if (hasPlayer && pDist < 168.0) continue;
                double awayDot = ((px - u.x) / dSelf) * ax + ((pz - u.z) / dSelf) * az;
                double score = (pDist >= 180.0 ? 2500.0 : pDist * 10.0)
                        + awayDot * 350.0
                        - Math.abs(dSelf - 220.0) * 0.8;
                if (score > bestScore) {
                    bestScore = score;
                    best = new Vec3(px, py, pz);
                }
            }
        }
        if (best != null && (!hasPlayer || minAlivePlayerDistXZ(ow, best.x, best.z) >= 168.0)) {
            ENEMY_SHUTTLE_RETREAT_GOAL.put(u.id, best);
            return best;
        }
        // Synthetic test-world fallback when zero ROAD_SEGMENTs exist
        if (u.originStopId != null && !u.originStopId.isBlank() && !"hq".equals(u.originStopId)) {
            StructureRegistry.StructureEntry orig = reg.get(u.originStopId);
            if (orig != null) {
                double ocx = (orig.minX() + orig.maxX()) * 0.5 + 0.5;
                double ocz = (orig.minZ() + orig.maxZ()) * 0.5 + 0.5;
                if (Math.hypot(ocx - u.x, ocz - u.z) > 30.0) {
                    double[] ext = resolveOutpostExteriorPoint(data, orig, u.x, u.z, 20.5);
                    if (minAlivePlayerDistXZ(ow, ext[0], ext[2]) >= 168.0) {
                        Vec3 fallback = new Vec3(ext[0], ext[1], ext[2]);
                        ENEMY_SHUTTLE_RETREAT_GOAL.put(u.id, fallback);
                        return fallback;
                    }
                }
            }
        }
        double bestFx = u.x + ax * 200.0;
        double bestFz = u.z + az * 200.0;
        if (hasPlayer) {
            // Maximize minimum distance from ALL alive players (avoids running away from Player A into Player B)
            double bestMinPd = minAlivePlayerDistXZ(ow, bestFx, bestFz);
            for (int k = 0; k < 12; k++) {
                double ang = (Math.PI * 2.0 * k) / 12.0;
                double cx = u.x + Math.cos(ang) * 200.0;
                double cz = u.z + Math.sin(ang) * 200.0;
                double pd = minAlivePlayerDistXZ(ow, cx, cz);
                if (pd > bestMinPd) {
                    bestMinPd = pd;
                    bestFx = cx;
                    bestFz = cz;
                }
            }
        }
        Vec3 farFallback = new Vec3(bestFx, u.y, bestFz);
        ENEMY_SHUTTLE_RETREAT_GOAL.put(u.id, farFallback);
        return farFallback;
    }

    /**
     * Sweeps a unit holding a 49x49 outpost perimeter ring around toward the nearest opposing
     * attacker/defender within 44m so opposite-side units never stand idle across the fortress wall.
     */
    static double[] findOpposingPerimeterSweepPoint(
            ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord self,
            double selfX, double selfZ, StructureRegistry.StructureEntry op
    ) {
        if (self == null || data == null || op == null) return null;
        double ocx = (op.minX() + op.maxX()) * 0.5 + 0.5;
        double ocz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
        WarfrontStore ws = data.getWarfrontStore();
        double oppX = Double.NaN;
        double oppZ = Double.NaN;
        double bestD2 = 44.0 * 44.0;
        for (WarfrontStore.SquadUnitRecord o : ws.allUnits()) {
            if (!o.alive || o.faction == self.faction || o.isShuttleApc || o.isAirborne) continue;
            if (o.ridingVehicleId != null && !o.ridingVehicleId.isBlank()) continue;
            double dx = o.x - ocx;
            double dz = o.z - ocz;
            double d2 = dx * dx + dz * dz;
            if (d2 < bestD2) {
                bestD2 = d2;
                oppX = o.x;
                oppZ = o.z;
            }
        }
        if (self.faction == WarfrontStore.Faction.ENEMY && ow != null && ow.getServer() != null) {
            for (ServerPlayer sp : ow.getServer().getPlayerList().getPlayers()) {
                if (!sp.isAlive() || sp.level() != ow || sp.isSpectator() || sp.isCreative()) continue;
                if (com.starfall.bastion.core.DownedAndRelicManager.isPlayerDowned(ow.getServer(), sp.getUUID())) continue;
                double dx = sp.getX() - ocx;
                double dz = sp.getZ() - ocz;
                double d2 = dx * dx + dz * dz;
                if (d2 < bestD2) {
                    bestD2 = d2;
                    oppX = sp.getX();
                    oppZ = sp.getZ();
                }
            }
            for (var comp : data.getCompanionStore().allCompanions()) {
                if (!comp.alive) continue;
                double dx = comp.x - ocx;
                double dz = comp.z - ocz;
                double d2 = dx * dx + dz * dz;
                if (d2 < bestD2) {
                    bestD2 = d2;
                    oppX = comp.x;
                    oppZ = comp.z;
                }
            }
        }
        if (Double.isNaN(oppX)) return null;
        double selfAng = Math.atan2(selfZ - ocz, selfX - ocx);
        double oppAng = Math.atan2(oppZ - ocz, oppX - ocx);
        double delta = Mth.wrapDegrees((float) Math.toDegrees(oppAng - selfAng));
        double clampedDelta = Math.abs(delta) > 165.0
                ? ((self.slotIndex & 1) == 0 ? 34.0 : -34.0)
                : Math.max(-34.0, Math.min(34.0, delta));
        double fanRad = ((self.slotIndex & 3) - 1.5) * 0.08;
        double stepRad = Math.toRadians(clampedDelta) + (clampedDelta >= 0.0 ? -fanRad : fanRad);
        return computeGarrisonRingPos(op, ocx, ocz, selfAng + stepRad);
    }

    private static Vec3 resolveObjectivePos(CampaignSavedData data, WarfrontStore.SquadUnitRecord u) {
        return resolveObjectivePos(null, data, u);
    }

    private static Vec3 resolveObjectivePos(ServerLevel ow, CampaignSavedData data, WarfrontStore.SquadUnitRecord u) {
        if (u.isShuttleApc && u.shuttleReturning && u.faction == WarfrontStore.Faction.ENEMY) {
            return resolveEnemyShuttleOffscreenRetreatGoal(ow, data, u);
        }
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

        // Shuttle returning to HQ uses safe HQ rally staging directly
        if (u.isShuttleApc && u.shuttleReturning && "hq".equals(u.targetOutpostId)) {
            if (cachedSafeHqRallyGoal != null) return cachedSafeHqRallyGoal;
            return hq == null ? null : new Vec3(hq.x() + 10.5, hq.y() + 1.0, hq.z() + 10.5);
        }

        // Dismounted frontline sector patrol toggles between staging stop and peer outpost contact road
        if (!u.isVehicle && !u.isGarrison && !u.isShuttleApc
                && u.patrolPeerOutpostId != null && !u.patrolPeerOutpostId.isBlank()
                && !u.patrolPeerOutpostId.equals(u.originStopId)) {
            String activeStop = u.patrolReverse ? u.originStopId : u.patrolPeerOutpostId;
            if (activeStop != null && !activeStop.isBlank() && !"hq".equals(activeStop)) {
                StructureRegistry.StructureEntry op = reg.get(activeStop);
                if (op != null) {
                    double[] ext = resolveOutpostPointForUnit(data, op, u);
                    return new Vec3(ext[0], ext[1], ext[2]);
                }
            }
        }

        // Friendly HOLD_OUTPOSTS dismounted infantry push the opposing enemy outpost (origin-defense guard included)
        if (u.faction == WarfrontStore.Faction.FRIENDLY && !u.isVehicle && !u.isShuttleApc) {
            String effTarget = resolveEffectiveInfantryTargetId(data, ws, u);
            if (!effTarget.isBlank() && !"hq".equals(effTarget)) {
                StructureRegistry.StructureEntry effOp = reg.get(effTarget);
                if (effOp != null) {
                    double[] ext = resolveOutpostPointForUnit(data, effOp, u);
                    return new Vec3(ext[0], ext[1], ext[2]);
                }
            } else if ("hq".equals(effTarget)) {
                return cachedSafeHqRallyGoal != null ? cachedSafeHqRallyGoal
                        : (hq == null ? null : new Vec3(hq.x() + 10.5, hq.y() + 1.0, hq.z() + 10.5));
            }
            if (ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS && cachedHoldOutpostGoal != null) {
                return cachedHoldOutpostGoal;
            }
        }

        if (u.targetOutpostId != null && !u.targetOutpostId.isBlank() && !"hq".equals(u.targetOutpostId)) {
            StructureRegistry.StructureEntry op = reg.get(u.targetOutpostId);
            if (op != null) {
                double[] ext = resolveOutpostPointForUnit(data, op, u);
                return new Vec3(ext[0], ext[1], ext[2]);
            }
        }
        if (cachedSafeHqRallyGoal != null) return cachedSafeHqRallyGoal;
        if (hq == null) return null;
        return new Vec3(hq.x() + 10.5, hq.y() + 1.0, hq.z() + 10.5);
    }

    private static boolean isEmptyReturningShuttleEntity(WarfrontStore ws, Entity e) {
        if (ws == null || !(e instanceof VehicleEntity) || !isWarfrontEntity(e)) return false;
        String candUid = extractUnitId(e);
        WarfrontStore.SquadUnitRecord candRec = candUid != null ? ws.getUnit(candUid) : null;
        return candRec != null && candRec.isShuttleApc && candRec.shuttleReturning && countRidingPassengers(ws, candRec.id) == 0;
    }

    private static double[] resolveFixedReferenceXZ(
            CampaignSavedData data, StructureRegistry.StructureEntry op, WarfrontStore.SquadUnitRecord u
    ) {
        double cx = (op.minX() + op.maxX()) * 0.5 + 0.5;
        double cz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
        // Outbound friendly APC targeting a friendly staging outpost drops troops on the FORWARD
        // side facing its patrolPeerOutpostId (the opposing enemy outpost).
        if (data != null && u != null && u.isShuttleApc && !u.shuttleReturning
                && u.faction == WarfrontStore.Faction.FRIENDLY
                && op.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                && u.patrolPeerOutpostId != null && !u.patrolPeerOutpostId.isBlank()
                && !u.patrolPeerOutpostId.equals(op.id())) {
            StructureRegistry.StructureEntry advOp = data.getStructureRegistry().get(u.patrolPeerOutpostId);
            if (advOp != null) {
                return new double[]{(advOp.minX() + advOp.maxX()) * 0.5 + 0.5, (advOp.minZ() + advOp.maxZ()) * 0.5 + 0.5};
            }
        }
        if (data != null && u != null && u.originStopId != null && !u.originStopId.isBlank()
                && !"hq".equals(u.originStopId) && !u.originStopId.equals(op.id())) {
            StructureRegistry.StructureEntry origOp = data.getStructureRegistry().get(u.originStopId);
            if (origOp != null) {
                return new double[]{(origOp.minX() + origOp.maxX()) * 0.5 + 0.5, (origOp.minZ() + origOp.maxZ()) * 0.5 + 0.5};
            }
        }
        SiteAnchor hq = data != null ? data.getHqAnchor() : null;
        if (hq != null) {
            return new double[]{hq.x() + 0.5, hq.z() + 0.5};
        }
        return new double[]{cx + 1.0, cz};
    }

    public static double[] resolveOutpostPointForUnit(
            CampaignSavedData data, StructureRegistry.StructureEntry op, WarfrontStore.SquadUnitRecord u
    ) {
        double cx = (op.minX() + op.maxX()) * 0.5 + 0.5;
        double cz = (op.minZ() + op.maxZ()) * 0.5 + 0.5;
        double[] ref = resolveFixedReferenceXZ(data, op, u);
        int sqHash = (u != null && u.squadId != null) ? u.squadId.hashCode() : 0;
        int slotIdx = u != null ? u.slotIndex : 0;
        boolean isVeh = u != null && u.isVehicle;
        return WarfrontDirectorLogic.resolveFixedOutpostApproachPoint(
                cx, op.originY() + 1.0, cz, ref[0], ref[1], isVeh, sqHash, slotIdx
        );
    }

    /**
     * Dynamically retargets friendly and enemy squads on outpost capture or loss:
     * - On FRIENDLY capture: push victorious HOLD_OUTPOSTS infantry/spearheads & outbound shuttle drop-peers
     *   forward to the next enemy outpost.
     * - On ENEMY loss: retarget outbound HOLD_OUTPOSTS shuttles/riders to surviving staging outpost,
     *   update dismounted infantry targets, and push surviving enemy squads onto an adjacent friendly outpost.
     */
    public static void onOutpostOwnershipChanged(
            ServerLevel ow, CampaignSavedData data, String outpostId, WarfrontStore.Faction nextOwner
    ) {
        cachedHoldOutpostGoal = null;
        if (data == null || outpostId == null || outpostId.isBlank()) return;
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry reg = data.getStructureRegistry();
        boolean changed = false;

        if (nextOwner == WarfrontStore.Faction.FRIENDLY) {
            // Always release/retarget any surviving enemy garrisons tied to outpostId BEFORE order early-return
            // so defenders pushed outside contestRadius=24m are never orphaned forever.
            String fallbackEnemyStop = "hq";
            var adjCap = OutpostContestAndContractService.getCachedAdjacency(data);
            for (String nb : adjCap.neighbors().getOrDefault(outpostId, Set.of())) {
                StructureRegistry.StructureEntry nbOp = reg.get(nb);
                WarfrontStore.OutpostWarState nbSt = ws.getOutpost(nb);
                boolean isEnemyNb = nbSt != null ? nbSt.owner == WarfrontStore.Faction.ENEMY
                        : (nbOp != null && nbOp.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY);
                if (isEnemyNb && nbOp != null) {
                    fallbackEnemyStop = nb;
                    break;
                }
            }
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!u.alive || u.faction != WarfrontStore.Faction.ENEMY || !u.isGarrison) continue;
                if (!outpostId.equals(u.laneKey)) continue;
                boolean ridingInbound = u.ridingVehicleId != null && !u.ridingVehicleId.isBlank();
                u.isGarrison = false;
                u.laneKey = "";
                u.originStopId = ridingInbound ? u.originStopId : outpostId;
                u.targetOutpostId = ridingInbound ? outpostId : fallbackEnemyStop;
                u.patrolPeerOutpostId = "";
                u.patrolReverse = false;
                UNIT_ROUTE_CACHE.remove(u.id);
                UNIT_WP_IDX.remove(u.id);
                UNIT_ROUTE_GEN.remove(u.id);
                if (u.squadId != null && !u.squadId.isBlank()) {
                    SQUAD_ROUTE_CACHE.remove(u.squadId);
                }
                changed = true;
            }
            if (ws.getFriendlyOrder() != WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS) {
                if (changed) data.setDirty();
                return;
            }
            String nextAdv = resolveFriendlyInfantryAdvanceTargetId(data, ws, outpostId);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!u.alive || u.faction != WarfrontStore.Faction.FRIENDLY) continue;
                if (u.isShuttleApc && u.shuttleReturning) continue;
                boolean isOutboundShuttle = u.isShuttleApc && !u.shuttleReturning;
                boolean isMountedRider = u.ridingVehicleId != null && !u.ridingVehicleId.isBlank();
                if (isOutboundShuttle || isMountedRider) {
                    if (outpostId.equals(u.targetOutpostId) || outpostId.equals(u.patrolPeerOutpostId)) {
                        u.patrolPeerOutpostId = nextAdv;
                        UNIT_ROUTE_CACHE.remove(u.id);
                        UNIT_WP_IDX.remove(u.id);
                        UNIT_ROUTE_GEN.remove(u.id);
                        changed = true;
                    }
                } else if (outpostId.equals(u.targetOutpostId) || outpostId.equals(u.patrolPeerOutpostId)) {
                    u.originStopId = outpostId;
                    u.targetOutpostId = nextAdv;
                    u.patrolPeerOutpostId = "";
                    u.patrolReverse = false;
                    UNIT_ROUTE_CACHE.remove(u.id);
                    UNIT_WP_IDX.remove(u.id);
                    UNIT_ROUTE_GEN.remove(u.id);
                    if (u.squadId != null && !u.squadId.isBlank()) {
                        SQUAD_ROUTE_CACHE.remove(u.squadId);
                    }
                    changed = true;
                }
            }
            if (changed) data.setDirty();
            return;
        }

        // nextOwner == ENEMY
        if (ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS) {
            boolean anyFriendlyOutpostLeft = false;
            for (StructureRegistry.StructureEntry se : reg.all()) {
                if (se.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                    WarfrontStore.OutpostWarState ost = ws.getOutpost(se.id());
                    if (ost == null || ost.owner == WarfrontStore.Faction.FRIENDLY) {
                        anyFriendlyOutpostLeft = true;
                        break;
                    }
                }
            }
            String nextStaging = resolveFriendlyShuttleStagingTargetId(data, ws);
            if (anyFriendlyOutpostLeft && outpostId.equals(nextStaging)) {
                nextStaging = "hq";
            }
            String nextAdv = resolveFriendlyInfantryAdvanceTargetId(data, ws, nextStaging);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!u.alive || u.faction != WarfrontStore.Faction.FRIENDLY) continue;
                if (u.isShuttleApc && u.shuttleReturning) continue;
                boolean targetLost = outpostId.equals(u.targetOutpostId);
                boolean peerLost = outpostId.equals(u.patrolPeerOutpostId);
                boolean origLost = outpostId.equals(u.originStopId);
                if (!targetLost && !peerLost && !origLost) continue;
                boolean isOutboundShuttle = u.isShuttleApc && !u.shuttleReturning;
                boolean isMountedRider = u.ridingVehicleId != null && !u.ridingVehicleId.isBlank();
                if (isOutboundShuttle || isMountedRider) {
                    if (targetLost) u.targetOutpostId = nextStaging;
                    if (origLost) u.originStopId = (!isOutboundShuttle && anyFriendlyOutpostLeft) ? nextStaging : "hq";
                    if (peerLost || targetLost) u.patrolPeerOutpostId = nextAdv;
                } else {
                    if (origLost) u.originStopId = anyFriendlyOutpostLeft ? nextStaging : "hq";
                    if (targetLost) {
                        u.targetOutpostId = (!anyFriendlyOutpostLeft && nextAdv != null && !nextAdv.isBlank())
                                ? nextAdv
                                : ((!outpostId.equals(nextAdv) && nextAdv != null && !nextAdv.isBlank()) ? nextAdv : nextStaging);
                    }
                    u.patrolPeerOutpostId = "";
                    u.patrolReverse = false;
                }
                UNIT_ROUTE_CACHE.remove(u.id);
                UNIT_WP_IDX.remove(u.id);
                UNIT_ROUTE_GEN.remove(u.id);
                if (u.squadId != null && !u.squadId.isBlank()) {
                    SQUAD_ROUTE_CACHE.remove(u.squadId);
                }
                changed = true;
            }
        }
        // Push surviving non-garrison enemy squads that captured outpostId onto an adjacent friendly outpost (or HQ)
        String nextEnemyGoal = "hq";
        var adj = OutpostContestAndContractService.getCachedAdjacency(data);
        for (String nb : adj.neighbors().getOrDefault(outpostId, Set.of())) {
            StructureRegistry.StructureEntry nbOp = reg.get(nb);
            WarfrontStore.OutpostWarState nbSt = ws.getOutpost(nb);
            boolean isFriendlyNb = nbSt != null ? nbSt.owner == WarfrontStore.Faction.FRIENDLY
                    : (nbOp != null && nbOp.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
            if (isFriendlyNb && nbOp != null) {
                nextEnemyGoal = nb;
                break;
            }
        }
        for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
            if (!u.alive || u.faction != WarfrontStore.Faction.ENEMY || u.isGarrison || u.isShuttleApc || u.isContractTarget) continue;
            if (!outpostId.equals(u.targetOutpostId)) continue;
            u.originStopId = outpostId;
            u.targetOutpostId = nextEnemyGoal;
            u.patrolPeerOutpostId = "";
            u.patrolReverse = false;
            UNIT_ROUTE_CACHE.remove(u.id);
            UNIT_WP_IDX.remove(u.id);
            UNIT_ROUTE_GEN.remove(u.id);
            if (u.squadId != null && !u.squadId.isBlank()) {
                SQUAD_ROUTE_CACHE.remove(u.squadId);
            }
            changed = true;
        }
        if (changed) {
            data.setDirty();
        }
    }

    private static void flipSquadPatrolLeg(WarfrontStore ws, String squadId) {
        if (ws == null || squadId == null || squadId.isBlank()) return;
        boolean nextReverse = false;
        boolean found = false;
        for (WarfrontStore.SquadUnitRecord m : ws.allUnits()) {
            if (!m.alive || m.isVehicle || m.isShuttleApc || !squadId.equals(m.squadId)) continue;
            if (!found) {
                nextReverse = !m.patrolReverse;
                found = true;
            }
            m.patrolReverse = nextReverse;
            UNIT_WP_IDX.put(m.id, 0);
        }
        if (found) {
            SQUAD_ROUTE_CACHE.remove(squadId);
        }
    }

    public static String resolveFriendlyShuttleStagingTargetId(CampaignSavedData data, WarfrontStore ws) {
        StructureRegistry reg = data.getStructureRegistry();
        SiteAnchor hq = data.getHqAnchor();
        int hqX = hq != null ? hq.x() : 0;
        int hqZ = hq != null ? hq.z() : 0;
        return switch (ws.getFriendlyOrder()) {
            case DEFEND_HQ, RALLY -> "hq";
            case HOLD_OUTPOSTS -> {
                var adj = OutpostContestAndContractService.getCachedAdjacency(data);
                var pair = WarfrontDirectorLogic.pickActiveFrontlinePair(adj, reg, ws, hqX, hqZ);
                String candId = pair.friendlyOutpostId();
                if (!candId.isEmpty()) {
                    StructureRegistry.StructureEntry op = reg.get(candId);
                    if (op != null && op.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                        yield candId;
                    }
                }
                if (!pair.enemyOutpostId().isEmpty() && reg.get(pair.enemyOutpostId()) != null) {
                    yield pair.enemyOutpostId();
                }
                yield "hq";
            }
            case ASSAULT -> {
                String assaultId = ws.getAssaultTargetOutpostId();
                if (assaultId == null || assaultId.isBlank()) yield "hq";
                StructureRegistry.StructureEntry assaultOp = reg.get(assaultId);
                if (assaultOp != null && assaultOp.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY && hq != null) {
                    double ax = (assaultOp.minX() + assaultOp.maxX()) * 0.5 + 0.5;
                    double az = (assaultOp.minZ() + assaultOp.maxZ()) * 0.5 + 0.5;
                    double dHqAssault = Math.hypot(ax - hqX, az - hqZ);
                    var adj = OutpostContestAndContractService.getCachedAdjacency(data);
                    String bestNb = null;
                    double bestDist = Double.MAX_VALUE;
                    for (String nb : adj.neighbors().getOrDefault(assaultId, Set.of())) {
                        StructureRegistry.StructureEntry nbOp = reg.get(nb);
                        WarfrontStore.OutpostWarState nbSt = ws.getOutpost(nb);
                        boolean isFriendly = nbSt != null ? nbSt.owner == WarfrontStore.Faction.FRIENDLY
                                : (nbOp != null && nbOp.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY);
                        if (!isFriendly || nbOp == null) continue;
                        double nx = (nbOp.minX() + nbOp.maxX()) * 0.5 + 0.5;
                        double nz = (nbOp.minZ() + nbOp.maxZ()) * 0.5 + 0.5;
                        double dHqNb = Math.hypot(nx - hqX, nz - hqZ);
                        double dNbAssault = Math.hypot(ax - nx, az - nz);
                        if (dHqNb > 65.0 && dNbAssault < dHqAssault && dNbAssault < bestDist) {
                            bestDist = dNbAssault;
                            bestNb = nb;
                        }
                    }
                    if (bestNb != null) yield bestNb;
                }
                yield (assaultOp != null && (assaultOp.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                        || assaultOp.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY))
                        ? assaultId : "hq";
            }
        };
    }

    public static String resolveFriendlyInfantryAdvanceTargetId(CampaignSavedData data, WarfrontStore ws, String stagingStopId) {
        StructureRegistry reg = data.getStructureRegistry();
        SiteAnchor hq = data.getHqAnchor();
        int hqX = hq != null ? hq.x() : 0;
        int hqZ = hq != null ? hq.z() : 0;
        return switch (ws.getFriendlyOrder()) {
            case DEFEND_HQ, RALLY -> "hq";
            case ASSAULT -> {
                String a = ws.getAssaultTargetOutpostId();
                yield (a != null && !a.isBlank() && reg.get(a) != null) ? a : "hq";
            }
            case HOLD_OUTPOSTS -> {
                var adj = OutpostContestAndContractService.getCachedAdjacency(data);
                if (stagingStopId != null && !stagingStopId.isBlank() && !"hq".equals(stagingStopId)) {
                    StructureRegistry.StructureEntry sOp = reg.get(stagingStopId);
                    WarfrontStore.OutpostWarState sSt = ws.getOutpost(stagingStopId);
                    boolean stagingIsEnemy = sSt != null ? sSt.owner == WarfrontStore.Faction.ENEMY
                            : (sOp != null && sOp.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY);
                    if (sOp != null && stagingIsEnemy) {
                        // On all-enemy maps where stagingStopId itself is still uncaptured, capture it first!
                        yield stagingStopId;
                    }
                    double sx = sOp != null ? (sOp.minX() + sOp.maxX()) * 0.5 + 0.5 : hqX;
                    double sz = sOp != null ? (sOp.minZ() + sOp.maxZ()) * 0.5 + 0.5 : hqZ;
                    String bestEnemy = null;
                    double bestScore = -Double.MAX_VALUE;
                    for (String nb : adj.neighbors().getOrDefault(stagingStopId, Set.of())) {
                        StructureRegistry.StructureEntry nbOp = reg.get(nb);
                        WarfrontStore.OutpostWarState nbSt = ws.getOutpost(nb);
                        boolean isEnemy = nbSt != null ? nbSt.owner == WarfrontStore.Faction.ENEMY
                                : (nbOp != null && nbOp.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY);
                        if (!isEnemy || nbOp == null) continue;
                        double nx = (nbOp.minX() + nbOp.maxX()) * 0.5 + 0.5;
                        double nz = (nbOp.minZ() + nbOp.maxZ()) * 0.5 + 0.5;
                        double heat = nbSt != null ? nbSt.laneHeat : 0.0;
                        double score = heat * 4.0 - Math.hypot(nx - sx, nz - sz) * 0.02;
                        if (score > bestScore) {
                            bestScore = score;
                            bestEnemy = nb;
                        }
                    }
                    if (bestEnemy != null) yield bestEnemy;
                }
                var pair = WarfrontDirectorLogic.pickActiveFrontlinePair(adj, reg, ws, hqX, hqZ);
                if (!pair.enemyOutpostId().isEmpty()) {
                    yield pair.enemyOutpostId();
                }
                if (stagingStopId != null && !stagingStopId.isBlank() && !"hq".equals(stagingStopId)) {
                    StructureRegistry.StructureEntry sCheck = reg.get(stagingStopId);
                    if (sCheck != null && (sCheck.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                            || sCheck.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY)) {
                        yield stagingStopId;
                    }
                }
                yield !pair.friendlyOutpostId().isEmpty() ? pair.friendlyOutpostId() : "hq";
            }
        };
    }

    private static String resolveEffectiveInfantryTargetId(CampaignSavedData data, WarfrontStore ws, WarfrontStore.SquadUnitRecord u) {
        if (u == null) return "";
        if (u.faction == WarfrontStore.Faction.FRIENDLY && !u.isVehicle
                && (u.ridingVehicleId == null || u.ridingVehicleId.isBlank())
                && ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS) {
            StructureRegistry reg = data.getStructureRegistry();
            // Origin-under-attack defense: pull back briefly to clear attackers actively capturing our staging outpost
            if (u.originStopId != null && !u.originStopId.isBlank() && !"hq".equals(u.originStopId)) {
                WarfrontStore.OutpostWarState origSt = ws.getOutpost(u.originStopId);
                StructureRegistry.StructureEntry origOp = reg.get(u.originStopId);
                if (origSt != null && origSt.owner == WarfrontStore.Faction.FRIENDLY
                        && origSt.contestProgress < -1.0 && origOp != null) {
                    double ocx = (origOp.minX() + origOp.maxX()) * 0.5 + 0.5;
                    double ocz = (origOp.minZ() + origOp.maxZ()) * 0.5 + 0.5;
                    if (Math.hypot(u.x - ocx, u.z - ocz) <= 140.0) {
                        return u.originStopId;
                    }
                }
            }
            // Auto-promote idle friendly squads parked at HQ or a friendly outpost toward the opposing enemy outpost
            StructureRegistry.StructureEntry curTarget = (u.targetOutpostId != null && !u.targetOutpostId.isBlank() && !"hq".equals(u.targetOutpostId))
                    ? reg.get(u.targetOutpostId) : null;
            boolean parkedAtHq = u.targetOutpostId == null || u.targetOutpostId.isBlank() || "hq".equals(u.targetOutpostId);
            boolean parkedAtFriendly = curTarget != null && curTarget.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY;
            if (parkedAtHq || (!u.isSpearhead && parkedAtFriendly)) {
                String adv = resolveFriendlyInfantryAdvanceTargetId(data, ws, u.targetOutpostId);
                if (adv != null && !adv.isBlank() && !adv.equals(u.targetOutpostId)) {
                    if (!parkedAtHq) {
                        u.originStopId = u.targetOutpostId;
                    }
                    u.targetOutpostId = adv;
                    u.patrolPeerOutpostId = "";
                    u.patrolReverse = false;
                    if (u.squadId != null && !u.squadId.isBlank()) {
                        SQUAD_ROUTE_CACHE.remove(u.squadId);
                    }
                }
            }
        }
        return u.targetOutpostId == null ? "" : u.targetOutpostId;
    }

    public static String resolveFriendlyOrderTargetId(CampaignSavedData data, WarfrontStore ws) {
        return resolveFriendlyShuttleStagingTargetId(data, ws);
    }

    private static void setAttr(AttributeInstance inst, double val) {
        if (inst != null) inst.setBaseValue(val);
    }
}
