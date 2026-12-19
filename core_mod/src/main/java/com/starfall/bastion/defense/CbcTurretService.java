package com.starfall.bastion.defense;

import com.simibubi.create.content.contraptions.glue.SuperGlueEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonStructureResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.level.PistonEvent;
import org.joml.Vector3f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import rbasamoyai.createbigcannons.cannon_control.contraption.PitchOrientedContraptionEntity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * System-only Create Big Cannons (CBC) multi-block AA & AG turrets mounted atop HQ_BASTION towers.
 * - T1 unlocks AG mounts; T2+ unlocks AA mounts scaling count, range, and DPS via defense.json.
 * - Programmatically builds real CannonMountBlockEntity + welded barrel blocks + SuperGlueEntity.
 * - Java fire control rotates real contraption Yaw/Pitch and fires zero-FF, zero-grief tracer volleys.
 * - Strict survival anti-tamper & zero-drop blockade across break, place, interact, attack, piston, explosion.
 */
public final class CbcTurretService {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallCbc");
    private static final Map<UUID, Long> LAST_WARN_MS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> WATCHDOG_COOLDOWN_TICKS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> WATCHDOG_FAIL_STREAK = new ConcurrentHashMap<>();

    private static volatile boolean reflectionInit = false;
    private static volatile Class<?> MOUNT_BE_CLASS;
    private static volatile Class<?> CANNON_BE_INTERFACE;
    private static volatile Method CANNON_BEHAVIOR_METHOD;
    private static volatile Method SET_CONNECTED_FACE_METHOD;
    private static volatile Method SET_WELDED_METHOD;
    private static volatile Method ASSEMBLE_METHOD;
    private static volatile Method DISASSEMBLE_METHOD;
    private static volatile Method IS_RUNNING_METHOD;
    private static volatile Method GET_CONTRAPTION_METHOD;
    private static volatile Method SET_YAW_METHOD;
    private static volatile Method SET_PITCH_METHOD;
    private static volatile Method APPLY_ROTATION_METHOD;
    private static volatile Method SEND_DATA_METHOD;
    private static volatile Field CANNON_YAW_FIELD;
    private static volatile Field CANNON_PITCH_FIELD;

    private CbcTurretService() {}

    public static void resetRuntime() {
        LAST_WARN_MS.clear();
        WATCHDOG_COOLDOWN_TICKS.clear();
        WATCHDOG_FAIL_STREAK.clear();
    }

    private static void ensureReflection() {
        if (reflectionInit) return;
        reflectionInit = true;
        try {
            Class<?> cls = Class.forName("rbasamoyai.createbigcannons.cannon_control.cannon_mount.CannonMountBlockEntity");
            MOUNT_BE_CLASS = cls;
            ASSEMBLE_METHOD = cls.getDeclaredMethod("assemble");
            ASSEMBLE_METHOD.setAccessible(true);
            DISASSEMBLE_METHOD = cls.getMethod("disassemble");
            IS_RUNNING_METHOD = cls.getMethod("isRunning");
            GET_CONTRAPTION_METHOD = cls.getMethod("getContraption");
            SET_YAW_METHOD = cls.getMethod("setYaw", float.class);
            SET_PITCH_METHOD = cls.getMethod("setPitch", float.class);
            APPLY_ROTATION_METHOD = cls.getDeclaredMethod("applyRotation");
            APPLY_ROTATION_METHOD.setAccessible(true);
            SEND_DATA_METHOD = cls.getMethod("sendData");
            try {
                CANNON_YAW_FIELD = cls.getDeclaredField("cannonYaw");
                CANNON_YAW_FIELD.setAccessible(true);
                CANNON_PITCH_FIELD = cls.getDeclaredField("cannonPitch");
                CANNON_PITCH_FIELD.setAccessible(true);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            LOGGER.warn("[StarfallCbc] Failed reflecting CannonMountBlockEntity: {}", t.toString());
        }
        try {
            Class<?> icbe = Class.forName("rbasamoyai.createbigcannons.cannons.ICannonBlockEntity");
            CANNON_BE_INTERFACE = icbe;
            CANNON_BEHAVIOR_METHOD = icbe.getMethod("cannonBehavior");
            Class<?> cbCls = Class.forName("rbasamoyai.createbigcannons.cannons.CannonBehavior");
            SET_CONNECTED_FACE_METHOD = cbCls.getMethod("setConnectedFace", Direction.class, boolean.class);
            SET_WELDED_METHOD = cbCls.getMethod("setWelded", Direction.class, boolean.class);
        } catch (Throwable t) {
            LOGGER.warn("[StarfallCbc] Failed reflecting CannonBehavior: {}", t.toString());
        }
    }

    private static boolean isBlockedNamespace(String ns) {
        return "create".equals(ns) || "createbigcannons".equals(ns) || "ritchiesprojectilelib".equals(ns);
    }

    public static boolean isBlockedBlockState(BlockState st) {
        if (st == null || st.isAir()) return false;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(st.getBlock());
        return key != null && isBlockedNamespace(key.getNamespace());
    }

    public static boolean isBlockedItemStack(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(st.getItem());
        return key != null && isBlockedNamespace(key.getNamespace());
    }

    public static boolean isCbcEntity(Entity e) {
        if (e == null) return false;
        if (e instanceof PitchOrientedContraptionEntity || e instanceof SuperGlueEntity) return true;
        ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        if (key != null && isBlockedNamespace(key.getNamespace())) return true;
        return e.getTags().contains("starfall_cbc_turret");
    }

    public static DefenseStore.CbcTurretRecord findNearRegisteredTurret(CampaignSavedData data, BlockPos pos, int radXZ, int dyBelow, int dyAbove) {
        if (data == null || pos == null) return null;
        int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
        for (DefenseStore.CbcTurretRecord t : data.getDefenseStore().allCbcTurrets()) {
            if (Math.abs(bx - t.mountX) <= radXZ && Math.abs(bz - t.mountZ) <= radXZ
                    && by >= (t.mountY - dyBelow) && by <= (t.mountY + dyAbove)) {
                return t;
            }
        }
        return null;
    }

    public static int syncBastionTurretsFromRegistry(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg) {
        StructureRegistry reg = data.getStructureRegistry();
        DefenseStore store = data.getDefenseStore();
        int reactorTier = store.getPower().reactorTier;
        int allowed = cfg.cbcMaxCount(reactorTier);
        List<StructureRegistry.StructureEntry> bastions = reg.listByKind(StructureRegistry.StructureKind.HQ_BASTION);

        int day = Math.max(1, data.getDayNumber());
        int synced = 0;
        boolean dirty = false;
        java.util.Set<String> allowedIds = new java.util.HashSet<>();
        for (int i = 0; i < bastions.size() && i < allowed; i++) {
            StructureRegistry.StructureEntry b = bastions.get(i);
            String tid = "cbc_" + b.id().replace(':', '_');
            allowedIds.add(tid);
            DefenseStore.CbcTurretRecord rec = store.getCbcTurret(tid);
            String desiredRole = (reactorTier >= 2 && (i % 2 == 1)) ? "friendly_aa" : "friendly_ag";
            String facing = facingFromRotation(b.rotation());
            int cx = (b.minX() + b.maxX()) / 2;
            int cz = (b.minZ() + b.maxZ()) / 2;
            int mountY = findBastionDeckY(ow, b, cx, cz);

            if (rec == null) {
                rec = new DefenseStore.CbcTurretRecord(tid);
                rec.bastionId = b.id();
                rec.mountX = cx;
                rec.mountY = mountY;
                rec.mountZ = cz;
                rec.role = desiredRole;
                rec.facing = facing;
                rec.tier = Math.max(1, reactorTier);
                rec.createdDay = day;
                store.putCbcTurret(rec);
                dirty = true;
            } else {
                int nextTier = Math.max(1, reactorTier);
                if (rec.tier != nextTier) {
                    rec.tier = nextTier;
                    dirty = true;
                }
                if (rec.mountY != mountY && !rec.assembled && ow.isLoaded(new BlockPos(cx, mountY, cz))) {
                    rec.mountX = cx;
                    rec.mountY = mountY;
                    rec.mountZ = cz;
                    dirty = true;
                }
            }
            if (store.removePendingDespawnCbcCoord(rec.mountX, rec.mountY, rec.mountZ)) {
                dirty = true;
            }
            if (rec.enabled && !rec.assembled && isAreaLoaded(ow, rec.mountX, rec.mountY, rec.mountZ, 4)) {
                int cd = WATCHDOG_COOLDOWN_TICKS.getOrDefault(rec.turretId, 0);
                if (cd <= 0) {
                    if (spawnAndAssemble(ow, rec)) {
                        WATCHDOG_COOLDOWN_TICKS.remove(rec.turretId);
                        WATCHDOG_FAIL_STREAK.remove(rec.turretId);
                        synced++;
                        dirty = true;
                    } else {
                        int streak = WATCHDOG_FAIL_STREAK.merge(rec.turretId, 1, Integer::sum);
                        int backoff = Math.min(600, 100 << Math.min(3, streak - 1));
                        WATCHDOG_COOLDOWN_TICKS.put(rec.turretId, backoff);
                    }
                }
            }
        }
        // Enforce cap / T0 gate on existing CBC turrets after tier drop or config reload
        for (DefenseStore.CbcTurretRecord existing : store.allCbcTurrets()) {
            if (reactorTier < 1 || !allowedIds.contains(existing.turretId)) {
                despawnTurretAtOrQueue(ow, store, existing.mountX, existing.mountY, existing.mountZ);
                store.removeCbcTurret(existing.turretId);
                WATCHDOG_COOLDOWN_TICKS.remove(existing.turretId);
                WATCHDOG_FAIL_STREAK.remove(existing.turretId);
                dirty = true;
            }
        }
        if (dirty) data.setDirty();
        return synced;
    }

    private static int findBastionDeckY(ServerLevel ow, StructureRegistry.StructureEntry b, int cx, int cz) {
        int fallback = Math.max(b.originY() + 6, b.maxY() - 1);
        BlockPos probe = new BlockPos(cx, b.maxY(), cz);
        if (!ow.isLoaded(probe)) return fallback;
        for (int y = b.maxY(); y >= b.originY() + 4; y--) {
            BlockState st = ow.getBlockState(new BlockPos(cx, y, cz));
            if (!st.isAir() && !isBlockedBlockState(st)) {
                return y + 1;
            }
        }
        return fallback;
    }

    private static String facingFromRotation(int rot) {
        int r = ((rot % 360) + 360) % 360;
        return switch (r) {
            case 90 -> "east";
            case 180 -> "south";
            case 270 -> "west";
            default -> "north";
        };
    }

    private static Direction parseFacing(String f) {
        if (f == null) return Direction.NORTH;
        return switch (f.trim().toLowerCase()) {
            case "south" -> Direction.SOUTH;
            case "east" -> Direction.EAST;
            case "west" -> Direction.WEST;
            default -> Direction.NORTH;
        };
    }

    private static String[] barrelBlocksForRole(String role) {
        if ("friendly_aa".equals(role)) {
            return new String[]{
                    "createbigcannons:steel_autocannon_breech",
                    "createbigcannons:steel_autocannon_recoil_spring",
                    "createbigcannons:steel_autocannon_barrel",
                    "createbigcannons:steel_autocannon_barrel"
            };
        }
        return new String[]{
                "createbigcannons:steel_sliding_breech",
                "createbigcannons:steel_cannon_chamber",
                "createbigcannons:steel_cannon_barrel",
                "createbigcannons:steel_cannon_barrel"
        };
    }

    private static Block blockOf(String id, Block fallback) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl != null && BuiltInRegistries.BLOCK.containsKey(rl)) {
            Block b = BuiltInRegistries.BLOCK.get(rl);
            if (b != null && b != Blocks.AIR) return b;
        }
        return fallback;
    }

    private static BlockState configureMountBlockState(Block mountBlk, Direction facing) {
        BlockState st = mountBlk.defaultBlockState();
        if (st.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            st = st.setValue(BlockStateProperties.HORIZONTAL_FACING, facing);
        }
        if (st.hasProperty(BlockStateProperties.VERTICAL_DIRECTION)) {
            st = st.setValue(BlockStateProperties.VERTICAL_DIRECTION, Direction.DOWN);
        }
        for (Property<?> prop : st.getProperties()) {
            if (prop instanceof BooleanProperty bp) {
                String pname = bp.getName();
                if ("assembly_powered".equals(pname) || "fire_powered".equals(pname)) {
                    st = st.setValue(bp, false);
                }
            }
        }
        return st;
    }

    private static void safeSetDirectional(ServerLevel level, BlockPos pos, String blockId, Direction facing) {
        Block blk = blockOf(blockId, Blocks.IRON_BLOCK);
        BlockState st = blk.defaultBlockState();
        if (st.hasProperty(BlockStateProperties.FACING)) {
            st = st.setValue(BlockStateProperties.FACING, facing);
        } else if (st.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
            st = st.setValue(BlockStateProperties.HORIZONTAL_FACING, facing);
        }
        level.setBlock(pos, st, 3);
    }

    private static void connectCannonPair(ServerLevel level, BlockPos posA, BlockPos posB, Direction dirAtoB) {
        if (CANNON_BE_INTERFACE == null || CANNON_BEHAVIOR_METHOD == null || SET_CONNECTED_FACE_METHOD == null) return;
        BlockEntity beA = level.getBlockEntity(posA);
        BlockEntity beB = level.getBlockEntity(posB);
        try {
            if (CANNON_BE_INTERFACE.isInstance(beA)) {
                Object beh = CANNON_BEHAVIOR_METHOD.invoke(beA);
                if (beh != null) {
                    SET_CONNECTED_FACE_METHOD.invoke(beh, dirAtoB, true);
                    if (SET_WELDED_METHOD != null) SET_WELDED_METHOD.invoke(beh, dirAtoB, true);
                    beA.setChanged();
                }
            }
            if (CANNON_BE_INTERFACE.isInstance(beB)) {
                Object beh = CANNON_BEHAVIOR_METHOD.invoke(beB);
                if (beh != null) {
                    SET_CONNECTED_FACE_METHOD.invoke(beh, dirAtoB.getOpposite(), true);
                    if (SET_WELDED_METHOD != null) SET_WELDED_METHOD.invoke(beh, dirAtoB.getOpposite(), true);
                    beB.setChanged();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean isMountRunning(BlockEntity be) {
        ensureReflection();
        if (be == null || MOUNT_BE_CLASS == null || !MOUNT_BE_CLASS.isInstance(be) || IS_RUNNING_METHOD == null) return false;
        try {
            return Boolean.TRUE.equals(IS_RUNNING_METHOD.invoke(be));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static PitchOrientedContraptionEntity getMountContraption(BlockEntity be) {
        ensureReflection();
        if (be == null || MOUNT_BE_CLASS == null || !MOUNT_BE_CLASS.isInstance(be) || GET_CONTRAPTION_METHOD == null) return null;
        try {
            Object res = GET_CONTRAPTION_METHOD.invoke(be);
            return (res instanceof PitchOrientedContraptionEntity pce) ? pce : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isAreaLoaded(ServerLevel ow, int mx, int my, int mz, int radius) {
        return ow.isLoaded(new BlockPos(mx, my, mz))
                && ow.isLoaded(new BlockPos(mx - radius, my, mz - radius))
                && ow.isLoaded(new BlockPos(mx + radius, my, mz - radius))
                && ow.isLoaded(new BlockPos(mx - radius, my, mz + radius))
                && ow.isLoaded(new BlockPos(mx + radius, my, mz + radius));
    }

    public static void despawnTurretAtOrQueue(ServerLevel ow, DefenseStore store, int mx, int my, int mz) {
        if (!despawnTurretAt(ow, mx, my, mz)) {
            store.addPendingDespawnCbcCoord(mx, my, mz);
        }
    }

    public static boolean despawnTurretAt(ServerLevel ow, int mx, int my, int mz) {
        BlockPos mountPos = new BlockPos(mx, my, mz);
        if (!isAreaLoaded(ow, mx, my, mz, 4)) return false;
        BlockEntity be = ow.getBlockEntity(mountPos);
        if (isMountRunning(be) && DISASSEMBLE_METHOD != null) {
            try {
                DISASSEMBLE_METHOD.invoke(be);
            } catch (Throwable ignored) {
            }
        }
        AABB box = new AABB(mx - 6, my - 3, mz - 6, mx + 7, my + 8, mz + 7);
        for (PitchOrientedContraptionEntity pce : ow.getEntitiesOfClass(PitchOrientedContraptionEntity.class, box)) {
            if (pce.getTags().contains("starfall_cbc_turret")) {
                try {
                    pce.disassemble();
                } catch (Throwable ignored) {
                }
                pce.discard();
            }
        }
        for (SuperGlueEntity g : ow.getEntitiesOfClass(SuperGlueEntity.class, box)) {
            if (g.getTags().contains("starfall_cbc_turret")) {
                g.discard();
            }
        }
        for (int dy = 0; dy <= 4; dy++) {
            for (int dz = -4; dz <= 4; dz++) {
                for (int dx = -4; dx <= 4; dx++) {
                    BlockPos p = new BlockPos(mx + dx, my + dy, mz + dz);
                    if (isBlockedBlockState(ow.getBlockState(p))) {
                        ow.setBlock(p, Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
        }
        return true;
    }

    public static boolean spawnAndAssemble(ServerLevel ow, DefenseStore.CbcTurretRecord rec) {
        if (ow == null || rec == null) return false;
        BlockPos mountPos = new BlockPos(rec.mountX, rec.mountY, rec.mountZ);
        if (!isAreaLoaded(ow, rec.mountX, rec.mountY, rec.mountZ, 4)) return false;

        ensureReflection();
        Direction facing = parseFacing(rec.facing);
        despawnTurretAt(ow, rec.mountX, rec.mountY, rec.mountZ);

        // Reinforced 3x3 pedestal flush beneath mount
        Block pedBlk = "friendly_aa".equals(rec.role)
                ? blockOf("oritech:iron_plating_block", Blocks.IRON_BLOCK)
                : blockOf("oritech:carbon_plating_block", Blocks.POLISHED_DEEPSLATE);
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                ow.setBlock(mountPos.offset(dx, -1, dz), pedBlk.defaultBlockState(), 2);
                for (int dy = 0; dy <= 5; dy++) {
                    if (dy == 0 && dx == 0 && dz == 0) continue;
                    ow.setBlock(mountPos.offset(dx, dy, dz), Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }

        Block mountBlk = blockOf("createbigcannons:cannon_mount", Blocks.IRON_BLOCK);
        ow.setBlock(mountPos, configureMountBlockState(mountBlk, facing), 3);
        ow.setBlock(mountPos.above(1), Blocks.AIR.defaultBlockState(), 3);

        String[] barrels = barrelBlocksForRole(rec.role);
        BlockPos startPos = mountPos.above(2);
        BlockPos endPos = startPos;
        for (int i = 0; i < barrels.length; i++) {
            BlockPos bp = startPos.relative(facing, i);
            ow.setBlock(bp.below(), Blocks.AIR.defaultBlockState(), 3);
            ow.setBlock(bp.above(), Blocks.AIR.defaultBlockState(), 3);
            safeSetDirectional(ow, bp, barrels[i], facing);
            if (i > 0) {
                connectCannonPair(ow, startPos.relative(facing, i - 1), bp, facing);
            }
            endPos = bp;
        }

        SuperGlueEntity glue = new SuperGlueEntity(ow, SuperGlueEntity.span(startPos, endPos));
        glue.addTag("starfall_cbc_turret");
        glue.setInvulnerable(true);
        ow.addFreshEntity(glue);

        BlockEntity be = ow.getBlockEntity(mountPos);
        if (be == null || MOUNT_BE_CLASS == null || !MOUNT_BE_CLASS.isInstance(be)) {
            LOGGER.warn("[StarfallCbc] CannonMountBlockEntity missing at {}", mountPos);
            rec.assembled = false;
            return false;
        }
        try {
            if (ASSEMBLE_METHOD != null) {
                ASSEMBLE_METHOD.invoke(be);
            }
        } catch (Throwable t) {
            LOGGER.warn("[StarfallCbc] assemble() failed at {}: {}", mountPos, t.toString());
            rec.assembled = false;
            return false;
        }

        PitchOrientedContraptionEntity pce = getMountContraption(be);
        if (!isMountRunning(be) || pce == null || !pce.isAlive()) {
            LOGGER.warn("[StarfallCbc] Mount not running after assemble at {}", mountPos);
            rec.assembled = false;
            return false;
        }
        pce.addTag("starfall_cbc_turret");
        pce.addTag("starfall_cbc_id_" + rec.turretId);
        pce.setInvulnerable(true);
        rec.assembled = true;
        rec.reassembleCount++;
        float initPitch = "friendly_aa".equals(rec.role) ? 40.0f : 0.0f;
        rotateAndAim(ow, rec, rec.yawDeg, initPitch);
        return true;
    }

    public static boolean rotateAndAim(ServerLevel ow, DefenseStore.CbcTurretRecord rec, float yawDeg, float pitchDeg) {
        BlockPos pos = new BlockPos(rec.mountX, rec.mountY, rec.mountZ);
        if (!ow.isLoaded(pos)) return false;
        BlockEntity be = ow.getBlockEntity(pos);
        PitchOrientedContraptionEntity pce = getMountContraption(be);
        if (!isMountRunning(be) || pce == null) return false;
        ensureReflection();

        float normYaw = Mth.wrapDegrees(yawDeg);
        float clampedPitch = Mth.clamp(pitchDeg, -pce.maximumDepression(), pce.maximumElevation());
        Direction dir = pce.getInitialOrientation();
        float sign = ((dir.getAxisDirection() == Direction.AxisDirection.POSITIVE) == (dir.getAxis() == Direction.Axis.X)) ? 1.0f : -1.0f;
        try {
            if (SET_YAW_METHOD != null) SET_YAW_METHOD.invoke(be, normYaw);
            if (SET_PITCH_METHOD != null) SET_PITCH_METHOD.invoke(be, clampedPitch);
            if (CANNON_YAW_FIELD != null) CANNON_YAW_FIELD.setFloat(be, normYaw);
            if (CANNON_PITCH_FIELD != null) CANNON_PITCH_FIELD.setFloat(be, clampedPitch);
            pce.yaw = normYaw;
            pce.prevYaw = normYaw;
            pce.pitch = clampedPitch * sign;
            pce.prevPitch = clampedPitch * sign;
            pce.setYRot(normYaw);
            pce.yRotO = normYaw;
            pce.setXRot(clampedPitch);
            pce.xRotO = clampedPitch;
            if (APPLY_ROTATION_METHOD != null) APPLY_ROTATION_METHOD.invoke(be);
            if (CANNON_YAW_FIELD != null) CANNON_YAW_FIELD.setFloat(be, normYaw);
            if (CANNON_PITCH_FIELD != null) CANNON_PITCH_FIELD.setFloat(be, clampedPitch);
            be.setChanged();
            if (SEND_DATA_METHOD != null) SEND_DATA_METHOD.invoke(be);
            rec.yawDeg = normYaw;
            rec.pitchDeg = clampedPitch;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void aimAt(ServerLevel ow, DefenseStore.CbcTurretRecord rec, double tx, double ty, double tz) {
        double dx = tx - (rec.mountX + 0.5);
        double dy = ty - (rec.mountY + 2.5);
        double dz = tz - (rec.mountZ + 0.5);
        double horiz = Math.hypot(dx, dz);
        float worldYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float elevDeg = (float) Math.toDegrees(Math.atan2(dy, Math.max(0.05, horiz)));
        rotateAndAim(ow, rec, worldYaw, elevDeg);
    }

    /** Unified tick + watchdog + zero-FF tracer fire control (also callable directly for Phase 6 raids). */
    public static int tickAll(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg, boolean cbcPowered, int dtTicks) {
        DefenseStore store = data.getDefenseStore();
        boolean dirtyDespawn = false;
        for (String coord : store.allPendingDespawnCbcCoords()) {
            String[] parts = coord.split(",");
            if (parts.length != 3) {
                store.removePendingDespawnCbcCoordKey(coord);
                dirtyDespawn = true;
                continue;
            }
            try {
                int cx = Integer.parseInt(parts[0]);
                int cy = Integer.parseInt(parts[1]);
                int cz = Integer.parseInt(parts[2]);
                if (despawnTurretAt(ow, cx, cy, cz)) {
                    store.removePendingDespawnCbcCoordKey(coord);
                    dirtyDespawn = true;
                }
            } catch (NumberFormatException ignored) {
                store.removePendingDespawnCbcCoordKey(coord);
                dirtyDespawn = true;
            }
        }
        if (dirtyDespawn) data.setDirty();

        int reactorTier = store.getPower().reactorTier;
        int allowed = cfg.cbcMaxCount(reactorTier);
        if (reactorTier < 1 || allowed <= 0) return 0;

        int shotsTotal = 0;
        double range = cfg.cbcRange(reactorTier);
        float baseDmg = (float) cfg.cbcDamage(reactorTier);
        DefenseStore.TurretFireMode mode = store.getTurretFireMode();

        for (DefenseStore.CbcTurretRecord rec : store.allCbcTurrets()) {
            if (rec.fireCooldownTicks > 0) {
                rec.fireCooldownTicks = Math.max(0, rec.fireCooldownTicks - dtTicks);
            }
            if (!rec.enabled) continue;
            BlockPos pos = new BlockPos(rec.mountX, rec.mountY, rec.mountZ);
            if (!ow.isLoaded(pos)) continue;

            // Watchdog reassembly with exponential backoff if mount block or contraption detached
            BlockEntity be = ow.getBlockEntity(pos);
            PitchOrientedContraptionEntity pce = getMountContraption(be);
            if (!isMountRunning(be) || pce == null || !pce.isAlive()) {
                if (!isAreaLoaded(ow, rec.mountX, rec.mountY, rec.mountZ, 4)) continue;
                int cd = WATCHDOG_COOLDOWN_TICKS.getOrDefault(rec.turretId, 0);
                if (cd > 0) {
                    WATCHDOG_COOLDOWN_TICKS.put(rec.turretId, Math.max(0, cd - dtTicks));
                    rec.assembled = false;
                } else if (spawnAndAssemble(ow, rec)) {
                    WATCHDOG_COOLDOWN_TICKS.remove(rec.turretId);
                    WATCHDOG_FAIL_STREAK.remove(rec.turretId);
                    data.setDirty();
                } else {
                    int streak = WATCHDOG_FAIL_STREAK.merge(rec.turretId, 1, Integer::sum);
                    int backoff = Math.min(600, 100 << Math.min(3, streak - 1));
                    WATCHDOG_COOLDOWN_TICKS.put(rec.turretId, backoff);
                    rec.assembled = false;
                    data.setDirty();
                }
            } else {
                WATCHDOG_COOLDOWN_TICKS.remove(rec.turretId);
                WATCHDOG_FAIL_STREAK.remove(rec.turretId);
            }

            if (!rec.assembled || !cbcPowered || rec.fireCooldownTicks > 0) continue;

            // Scan hostile targets in range using unified DefenseTargetingLogic (full vertical range clamped to world height)
            double minYScan = Math.max(ow.getMinBuildHeight(), rec.mountY - range);
            double maxYScan = Math.min(ow.getMaxBuildHeight(), rec.mountY + range);
            AABB scan = new AABB(
                    rec.mountX - range, minYScan, rec.mountZ - range,
                    rec.mountX + range + 1.0, maxYScan, rec.mountZ + range + 1.0
            );
            List<LivingEntity> entities = ow.getEntitiesOfClass(LivingEntity.class, scan, LivingEntity::isAlive);
            List<DefenseTargetingLogic.TargetCandidate> cands = new ArrayList<>();
            Map<String, LivingEntity> byId = new java.util.HashMap<>();
            for (LivingEntity le : entities) {
                if (MffsAllyFilter.isFriendlyPassThrough(le)) continue;
                boolean hostile = MffsAllyFilter.isExplicitEnemy(le);
                if (!hostile) continue;
                String id = le.getUUID().toString();
                double d2 = le.distanceToSqr(rec.mountX + 0.5, rec.mountY + 2.5, rec.mountZ + 0.5);
                boolean airborne = (le.getY() - rec.mountY) >= cfg.cbcAaMinHeightAboveMount()
                        || le.getTags().contains("starfall_air_unit") || le.getTags().contains("sb_tri_air");
                cands.add(new DefenseTargetingLogic.TargetCandidate(
                        id, le.getX(), le.getY() + le.getBbHeight() * 0.5, le.getZ(),
                        le.getHealth(), true, false, airborne, d2
                ));
                byId.put(id, le);
            }
            boolean aaOnly = "friendly_aa".equals(rec.role);
            DefenseTargetingLogic.TargetCandidate pick = DefenseTargetingLogic.selectBestTarget(
                    cands, mode, aaOnly, rec.mountY, cfg.cbcAaMinHeightAboveMount(), range
            );
            if (pick == null) continue;
            LivingEntity tgt = byId.get(pick.id());
            if (tgt == null || !tgt.isAlive() || MffsAllyFilter.isFriendlyPassThrough(tgt)) continue;

            aimAt(ow, rec, pick.x(), pick.y(), pick.z());
            fireTracerVolley(ow, rec, tgt, baseDmg, aaOnly);
            rec.fireCooldownTicks = cfg.cbcFireIntervalTicks();
            rec.shotsFired++;
            if (!tgt.isAlive() || tgt.getHealth() <= 0.0f) {
                rec.kills++;
            }
            shotsTotal++;
            data.setDirty();
        }
        return shotsTotal;
    }

    private static void fireTracerVolley(ServerLevel ow, DefenseStore.CbcTurretRecord rec, LivingEntity tgt, float dmg, boolean isAa) {
        double sx = rec.mountX + 0.5;
        double sy = rec.mountY + 2.6;
        double sz = rec.mountZ + 0.5;
        double tx = tgt.getX();
        double ty = tgt.getY() + tgt.getBbHeight() * 0.5;
        double tz = tgt.getZ();

        DustParticleOptions dust = new DustParticleOptions(
                isAa ? new Vector3f(0.2f, 0.9f, 1.0f) : new Vector3f(1.0f, 0.72f, 0.18f), 1.4f
        );
        int steps = 10;
        for (int i = 1; i <= steps; i++) {
            double t = i / (double) (steps + 1);
            ow.sendParticles(dust, sx + (tx - sx) * t, sy + (ty - sy) * t, sz + (tz - sz) * t, 1, 0.02, 0.02, 0.02, 0.0);
        }
        ow.sendParticles(ParticleTypes.SMOKE, sx, sy, sz, 3, 0.12, 0.12, 0.12, 0.01);
        ow.playSound(null, sx, sy, sz, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.BLOCKS, 0.75f, isAa ? 1.55f : 0.85f);
        // Zero friendly fire, zero block grief
        tgt.hurt(ow.damageSources().generic(), dmg);
    }

    public static int reassembleAll(ServerLevel ow, CampaignSavedData data) {
        DefenseStore store = data.getDefenseStore();
        int reactorTier = store.getPower().reactorTier;
        DefenseConfig cfg = com.starfall.bastion.config.StarfallConfig.get().defense();
        int maxAllowed = cfg.cbcMaxCount(reactorTier);
        if (reactorTier < 1 || maxAllowed <= 0) return 0;
        int count = 0;
        for (DefenseStore.CbcTurretRecord rec : store.allCbcTurrets()) {
            if (count >= maxAllowed) break;
            if (!rec.enabled) continue;
            if (isAreaLoaded(ow, rec.mountX, rec.mountY, rec.mountZ, 4)) {
                if (spawnAndAssemble(ow, rec)) {
                    count++;
                }
            }
        }
        data.setDirty();
        return count;
    }

    private static void warnPlayer(ServerPlayer sp, String msg) {
        if (sp == null) return;
        long now = System.currentTimeMillis();
        Long prev = LAST_WARN_MS.put(sp.getUUID(), now);
        if (prev == null || (now - prev) >= 400L) {
            sp.displayClientMessage(Component.literal(msg), true);
        }
    }

    private static void confiscateBlocked(ServerPlayer sp) {
        if (sp == null || sp.isCreative()) return;
        var inv = sp.getInventory();
        boolean changed = false;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (isBlockedItemStack(inv.getItem(i))) {
                inv.setItem(i, ItemStack.EMPTY);
                changed = true;
            }
        }
        if (changed) sp.inventoryMenu.broadcastChanges();
    }

    // --- Strict Survival Anti-Tamper & Zero-Drop Event Guards ---

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isCbcEntity(event.getTarget()) || isBlockedItemStack(event.getItemStack())) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            confiscateBlocked(sp);
            warnPlayer(sp, "§c[系統禁制] §fCBC 自動砲塔為系統武裝，禁止互動或操作。");
        }
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isCbcEntity(event.getTarget()) || isBlockedItemStack(event.getItemStack())) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            confiscateBlocked(sp);
            warnPlayer(sp, "§c[系統禁制] §fCBC 自動砲塔為系統武裝，禁止互動或操作。");
        }
    }

    public static void onAttackEntity(AttackEntityEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isCbcEntity(event.getTarget())) {
            event.setCanceled(true);
            warnPlayer(sp, "§c[系統禁制] §fCBC 自動砲塔受裝甲保護，禁止摧毀。");
        }
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        BlockState st = sl.getBlockState(event.getPos());
        boolean isOw = (sl == sl.getServer().overworld());
        boolean near = isOw && findNearRegisteredTurret(CampaignSavedData.get(sl), event.getPos(), 3, 2, 5) != null;
        if (isBlockedBlockState(st) || isBlockedItemStack(event.getItemStack()) || near) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            confiscateBlocked(sp);
            warnPlayer(sp, "§c[系統禁制] §fCreate／CBC 系統機構禁止生存模式操作或放置。");
        }
    }

    public static void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (isBlockedItemStack(event.getItemStack())) {
            event.setCanceled(true);
            event.setCancellationResult(InteractionResult.FAIL);
            confiscateBlocked(sp);
            warnPlayer(sp, "§c[系統禁制] §fCreate／CBC 物件僅供系統砲塔驅動，已回收。");
        }
    }

    public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        BlockState st = sl.getBlockState(event.getPos());
        boolean isOw = (sl == sl.getServer().overworld());
        if (isBlockedBlockState(st) || (isOw && findNearRegisteredTurret(CampaignSavedData.get(sl), event.getPos(), 3, 2, 5) != null)) {
            event.setCanceled(true);
            warnPlayer(sp, "§c[系統禁制] §fCBC 系統砲塔禁止敲毀。");
        }
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        Player p = event.getPlayer();
        if (p != null && p.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        boolean isOw = (sl == sl.getServer().overworld());
        if (isBlockedBlockState(event.getState()) || (isOw && findNearRegisteredTurret(CampaignSavedData.get(sl), event.getPos(), 3, 2, 5) != null)) {
            event.setCanceled(true);
            if (p instanceof ServerPlayer sp) {
                warnPlayer(sp, "§c[系統禁制] §fCreate／CBC 系統方塊零掉落防拆保護中。");
            }
        }
    }

    public static void onBlockDrops(BlockDropsEvent event) {
        if (isBlockedBlockState(event.getState())) {
            event.getDrops().clear();
            event.setCanceled(true);
        }
    }

    public static void onLivingDrops(LivingDropsEvent event) {
        if (isCbcEntity(event.getEntity())) {
            event.getDrops().clear();
            event.setCanceled(true);
        }
    }

    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        if (event.getEntity() instanceof Player p && p.isCreative()) return;
        boolean isOw = (sl == sl.getServer().overworld());
        if (isBlockedBlockState(event.getPlacedBlock())
                || (isOw && findNearRegisteredTurret(CampaignSavedData.get(sl), event.getPos(), 3, 2, 5) != null)) {
            event.setCanceled(true);
            if (event.getEntity() instanceof ServerPlayer sp) {
                confiscateBlocked(sp);
                warnPlayer(sp, "§c[系統禁制] §f禁止放置 Create／CBC 方塊或覆蓋系統砲塔。");
            }
        }
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        boolean isOw = (sl == sl.getServer().overworld());
        CampaignSavedData data = isOw ? CampaignSavedData.get(sl) : null;
        List<BlockPos> affected = event.getAffectedBlocks();
        if (affected == null || affected.isEmpty()) return;
        Iterator<BlockPos> it = affected.iterator();
        while (it.hasNext()) {
            BlockPos bp = it.next();
            if (isBlockedBlockState(sl.getBlockState(bp)) || (data != null && findNearRegisteredTurret(data, bp, 3, 2, 5) != null)) {
                it.remove();
            }
        }
    }

    public static void onPistonPre(PistonEvent.Pre event) {
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        boolean isOw = (sl == sl.getServer().overworld());
        CampaignSavedData data = isOw ? CampaignSavedData.get(sl) : null;
        if (isProtectedPiston(sl, data, event.getPos())
                || isProtectedPiston(sl, data, event.getFaceOffsetPos())
                || isProtectedPiston(sl, data, event.getFaceOffsetPos().relative(event.getDirection()))) {
            event.setCanceled(true);
            return;
        }
        PistonStructureResolver helper = event.getStructureHelper();
        if (helper != null && helper.resolve()) {
            Direction pushDir = helper.getPushDirection();
            for (BlockPos p : helper.getToPush()) {
                if (isProtectedPiston(sl, data, p) || isProtectedPiston(sl, data, p.relative(pushDir))) {
                    event.setCanceled(true);
                    return;
                }
            }
            for (BlockPos p : helper.getToDestroy()) {
                if (isProtectedPiston(sl, data, p)) {
                    event.setCanceled(true);
                    return;
                }
            }
        }
    }

    private static boolean isProtectedPiston(ServerLevel sl, CampaignSavedData data, BlockPos pos) {
        if (pos == null) return false;
        return isBlockedBlockState(sl.getBlockState(pos)) || (data != null && findNearRegisteredTurret(data, pos, 4, 3, 6) != null);
    }
}
