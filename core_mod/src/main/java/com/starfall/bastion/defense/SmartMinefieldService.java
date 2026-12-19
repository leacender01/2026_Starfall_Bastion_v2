package com.starfall.bastion.defense;

import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime manager for Phase 4 Smart Minefields:
 * - Strictly HQ 4 gates perimeter ONLY (zero minefields at outposts).
 * - Uses securitycraft:portable_radar atop securitycraft:reinforced_iron_block.
 * - 100% zero friendly fire (players/NPCs/convoys/vehicles/turrets immune) & zero terrain damage.
 * - During HQ blackout, armed mines can detonate ONE final time, then pause rearming until power returns.
 */
public final class SmartMinefieldService {
    private SmartMinefieldService() {}

    private static Block blockOrFallback(String id, Block fallback) {
        ResourceLocation rl = ResourceLocation.tryParse(id);
        if (rl != null && BuiltInRegistries.BLOCK.containsKey(rl)) {
            Block b = BuiltInRegistries.BLOCK.get(rl);
            if (b != null && b != Blocks.AIR) return b;
        }
        return fallback;
    }

    public static int deployAroundHqGates(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg) {
        StructureRegistry reg = data.getStructureRegistry();
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return 0;

        DefenseStore store = data.getDefenseStore();
        List<StructureRegistry.StructureEntry> gates = reg.listByKind(StructureRegistry.StructureKind.HQ_GATE);
        if (gates.isEmpty()) return 0;

        int perGate = Math.max(1, cfg.minefieldPerGateNodes());
        int outward = Math.max(3, cfg.minefieldGateOutwardOffset());
        int day = Math.max(1, data.getDayNumber());

        Block baseBlk = blockOrFallback("securitycraft:reinforced_iron_block", Blocks.IRON_BLOCK);
        Block sensorBlk = blockOrFallback("securitycraft:portable_radar", Blocks.HEAVY_WEIGHTED_PRESSURE_PLATE);

        List<DefenseStore.MinefieldNode> nodes = new ArrayList<>();
        int createdOrUpdated = 0;
        java.util.Set<String> validIds = new java.util.HashSet<>();
        List<DefenseStore.MinefieldNode> oldNodes = store.allMinefieldNodes();

        for (StructureRegistry.StructureEntry g : gates) {
            String gid = g.id();
            int gx = (g.minX() + g.maxX()) / 2;
            int gz = (g.minZ() + g.maxZ()) / 2;
            int outDx = 0;
            int outDz = 0;
            boolean spreadX = false;
            if (gid.contains("north")) {
                outDz = -1;
                spreadX = true;
            } else if (gid.contains("south")) {
                outDz = 1;
                spreadX = true;
            } else if (gid.contains("east")) {
                outDx = 1;
                spreadX = false;
            } else {
                outDx = -1;
                spreadX = false;
            }

            for (int i = 0; i < perGate; i++) {
                int lateral = (int) Math.round((i - (perGate - 1) / 2.0) * 4.0);
                int nx = gx + outDx * (outward + 8) + (spreadX ? lateral : 0);
                int nz = gz + outDz * (outward + 8) + (spreadX ? 0 : lateral);
                int ny = g.originY() + 1;
                if (ow.isLoaded(new BlockPos(nx, ny, nz))) {
                    int hSurf = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, nx, nz);
                    BlockPos topBlk = new BlockPos(nx, hSurf - 1, nz);
                    ResourceLocation tk = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(topBlk).getBlock());
                    if (tk != null && ("securitycraft:portable_radar".equals(tk.toString())
                            || "minecraft:heavy_weighted_pressure_plate".equals(tk.toString()))) {
                        hSurf--;
                    }
                    if (hSurf >= 48 && Math.abs(hSurf - (g.originY() + 1)) <= 6) {
                        ny = hSurf;
                    }
                }
                String nodeId = gid + "_mine_" + i;
                validIds.add(nodeId);
                DefenseStore.MinefieldNode existing = null;
                for (DefenseStore.MinefieldNode n : oldNodes) {
                    if (nodeId.equals(n.nodeId)) {
                        existing = n;
                        break;
                    }
                }
                if (existing == null) {
                    existing = new DefenseStore.MinefieldNode(nodeId, gid, nx, ny, nz);
                    existing.createdDay = day;
                } else if (existing.x != nx || existing.y != ny || existing.z != nz) {
                    clearNodeBlocksOrQueue(ow, store, List.of(existing));
                    DefenseStore.MinefieldNode moved = new DefenseStore.MinefieldNode(nodeId, gid, nx, ny, nz);
                    moved.armed = existing.armed;
                    moved.rearmTicksRemaining = existing.rearmTicksRemaining;
                    moved.triggeredCount = existing.triggeredCount;
                    moved.killCount = existing.killCount;
                    moved.createdDay = existing.createdDay;
                    moved.blocksPlaced = false;
                    existing = moved;
                }
                nodes.add(existing);
                store.removePendingClearMineCoord(existing.x, existing.y, existing.z);
                placeMineNodeBlocks(ow, existing, baseBlk, sensorBlk);
                createdOrUpdated++;
            }
        }
        // Clear any excess old minefield nodes if config shrank minefieldPerGateNodes
        List<DefenseStore.MinefieldNode> pruned = new ArrayList<>();
        for (DefenseStore.MinefieldNode old : oldNodes) {
            if (!validIds.contains(old.nodeId)) pruned.add(old);
        }
        if (!pruned.isEmpty()) {
            clearNodeBlocksOrQueue(ow, store, pruned);
        }
        store.replaceMinefieldNodes(nodes);
        data.setDirty();
        return createdOrUpdated;
    }

    public static void placeMineNodeBlocks(ServerLevel ow, DefenseStore.MinefieldNode n, Block baseBlk, Block sensorBlk) {
        BlockPos pos = new BlockPos(n.x, n.y, n.z);
        if (!ow.isLoaded(pos)) return;
        ow.setBlock(pos.below(), baseBlk.defaultBlockState(), 2);
        ow.setBlock(pos, sensorBlk.defaultBlockState(), 2);
        if (!ow.getBlockState(pos.above()).isAir()) {
            ow.setBlock(pos.above(), Blocks.AIR.defaultBlockState(), 2);
        }
        n.blocksPlaced = true;
    }

    private static boolean isMineSensorBlock(net.minecraft.world.level.block.state.BlockState st) {
        if (st == null || st.isAir()) return false;
        ResourceLocation k = BuiltInRegistries.BLOCK.getKey(st.getBlock());
        return k != null && ("securitycraft:portable_radar".equals(k.toString())
                || "minecraft:heavy_weighted_pressure_plate".equals(k.toString()));
    }

    public static void ensureBlocksPlaced(ServerLevel ow, CampaignSavedData data) {
        Block baseBlk = blockOrFallback("securitycraft:reinforced_iron_block", Blocks.IRON_BLOCK);
        Block sensorBlk = blockOrFallback("securitycraft:portable_radar", Blocks.HEAVY_WEIGHTED_PRESSURE_PLATE);
        DefenseStore store = data.getDefenseStore();
        boolean anyPlaced = false;
        for (DefenseStore.MinefieldNode n : store.getMinefieldNodesMutable()) {
            BlockPos pos = new BlockPos(n.x, n.y, n.z);
            if (ow.isLoaded(pos) && (!n.blocksPlaced || !isMineSensorBlock(ow.getBlockState(pos)))) {
                store.removePendingClearMineCoord(n.x, n.y, n.z);
                placeMineNodeBlocks(ow, n, baseBlk, sensorBlk);
                anyPlaced = true;
            }
        }
        if (anyPlaced) {
            data.setDirty();
        }
    }

    public static int tick(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg, boolean gridOnline, int dtTicks) {
        DefenseStore store = data.getDefenseStore();
        boolean dirtyClear = false;
        for (String coord : store.allPendingClearMineCoords()) {
            String[] parts = coord.split(",");
            if (parts.length != 3) {
                store.removePendingClearMineCoordKey(coord);
                dirtyClear = true;
                continue;
            }
            try {
                int cx = Integer.parseInt(parts[0]);
                int cy = Integer.parseInt(parts[1]);
                int cz = Integer.parseInt(parts[2]);
                BlockPos cp = new BlockPos(cx, cy, cz);
                if (ow.isLoaded(cp)) {
                    clearSingleNodeAt(ow, cp);
                    store.removePendingClearMineCoordKey(coord);
                    dirtyClear = true;
                }
            } catch (NumberFormatException ignored) {
                store.removePendingClearMineCoordKey(coord);
                dirtyClear = true;
            }
        }
        if (dirtyClear) data.setDirty();

        List<DefenseStore.MinefieldNode> nodes = store.getMinefieldNodesMutable();
        if (nodes.isEmpty()) return 0;

        double trigR = cfg.minefieldTriggerRadius();
        double blastR = cfg.minefieldBlastRadius();
        float dmg = (float) cfg.minefieldDamage();
        int detonated = 0;

        for (DefenseStore.MinefieldNode node : nodes) {
            BlockPos pos = new BlockPos(node.x, node.y, node.z);
            if (!ow.isLoaded(pos)) continue;

            boolean hostilePresent = false;
            if (node.armed) {
                AABB trigBox = new AABB(
                        node.x + 0.5 - trigR, node.y - 1.5, node.z + 0.5 - trigR,
                        node.x + 0.5 + trigR, node.y + 3.0, node.z + 0.5 + trigR
                );
                List<LivingEntity> cands = ow.getEntitiesOfClass(LivingEntity.class, trigBox, LivingEntity::isAlive);
                double trigRSq = trigR * trigR;
                for (LivingEntity le : cands) {
                    double dx = le.getX() - (node.x + 0.5);
                    double dz = le.getZ() - (node.z + 0.5);
                    if (dx * dx + dz * dz > trigRSq) continue;
                    if (MffsAllyFilter.isFriendlyPassThrough(le)) continue;
                    if (MffsAllyFilter.isExplicitEnemy(le)) {
                        hostilePresent = true;
                        break;
                    }
                }
            }

            DefenseTargetingLogic.MineTickDecision dec = DefenseTargetingLogic.stepMineNode(
                    node, cfg, gridOnline, hostilePresent, dtTicks
            );
            if (dec.triggerDetonate()) {
                detonated++;
                // Zero-grief, zero-FF detonation strictly hitting explicit hostiles
                AABB blastBox = new AABB(
                        node.x + 0.5 - blastR, node.y - 2.0, node.z + 0.5 - blastR,
                        node.x + 0.5 + blastR, node.y + 4.0, node.z + 0.5 + blastR
                );
                List<LivingEntity> targets = ow.getEntitiesOfClass(LivingEntity.class, blastBox, LivingEntity::isAlive);
                double blastRSq = blastR * blastR;
                for (LivingEntity le : targets) {
                    double dx = le.getX() - (node.x + 0.5);
                    double dz = le.getZ() - (node.z + 0.5);
                    if (dx * dx + dz * dz > blastRSq) continue;
                    if (MffsAllyFilter.isFriendlyPassThrough(le)) continue;
                    if (!MffsAllyFilter.isExplicitEnemy(le)) continue;
                    le.hurt(ow.damageSources().generic(), dmg);
                    if (!le.isAlive() || le.getHealth() <= 0.0f) {
                        node.killCount++;
                    }
                }
                ow.sendParticles(ParticleTypes.EXPLOSION, node.x + 0.5, node.y + 0.5, node.z + 0.5, 1, 0.2, 0.2, 0.2, 0.0);
                ow.sendParticles(ParticleTypes.ELECTRIC_SPARK, node.x + 0.5, node.y + 0.6, node.z + 0.5, 12, 0.8, 0.4, 0.8, 0.08);
                ow.playSound(null, node.x + 0.5, node.y + 0.5, node.z + 0.5, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.BLOCKS, 0.8f, 1.25f);
                data.setDirty();
            } else if (dec.rearmedNow()) {
                ow.sendParticles(ParticleTypes.HAPPY_VILLAGER, node.x + 0.5, node.y + 0.6, node.z + 0.5, 4, 0.25, 0.2, 0.25, 0.02);
                data.setDirty();
            }
        }
        return detonated;
    }

    private static void clearSingleNodeAt(ServerLevel ow, BlockPos pos) {
        ResourceLocation k = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(pos).getBlock());
        if (k != null && ("securitycraft".equals(k.getNamespace()) || "minecraft:heavy_weighted_pressure_plate".equals(k.toString()))) {
            ow.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
        }
        ResourceLocation kb = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(pos.below()).getBlock());
        if (kb != null && "securitycraft".equals(kb.getNamespace())) {
            ow.setBlock(pos.below(), Blocks.AIR.defaultBlockState(), 2);
        }
    }

    public static void clearNodeBlocksOrQueue(ServerLevel ow, DefenseStore store, List<DefenseStore.MinefieldNode> nodes) {
        for (DefenseStore.MinefieldNode n : nodes) {
            BlockPos pos = new BlockPos(n.x, n.y, n.z);
            if (ow.isLoaded(pos)) {
                clearSingleNodeAt(ow, pos);
            } else if (store != null) {
                store.addPendingClearMineCoord(n.x, n.y, n.z);
            }
        }
    }

    public static void clearNodeBlocks(ServerLevel ow, List<DefenseStore.MinefieldNode> nodes) {
        clearNodeBlocksOrQueue(ow, null, nodes);
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        Player p = event.getPlayer();
        if (p == null || p.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        BlockPos pos = event.getPos();
        for (DefenseStore.MinefieldNode n : CampaignSavedData.get(sl).getDefenseStore().getMinefieldNodesMutable()) {
            if (pos.getX() == n.x && pos.getZ() == n.z && (pos.getY() == n.y || pos.getY() == n.y - 1)) {
                event.setCanceled(true);
                p.displayClientMessage(Component.literal("§6[雷區防護] §f基地四門智能感應雷區受保護，禁止拆解。"), true);
                return;
            }
        }
    }

    public static void onExplosionDetonate(net.neoforged.neoforge.event.level.ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        var nodes = CampaignSavedData.get(sl).getDefenseStore().getMinefieldNodesMutable();
        if (nodes.isEmpty()) return;
        var affected = event.getAffectedBlocks();
        if (affected == null || affected.isEmpty()) return;
        affected.removeIf(bp -> {
            for (DefenseStore.MinefieldNode n : nodes) {
                if (bp.getX() == n.x && bp.getZ() == n.z && (bp.getY() == n.y || bp.getY() == n.y - 1)) return true;
            }
            return false;
        });
    }

    public static void onPistonPre(net.neoforged.neoforge.event.level.PistonEvent.Pre event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        var nodes = CampaignSavedData.get(sl).getDefenseStore().getMinefieldNodesMutable();
        if (nodes.isEmpty()) return;
        BlockPos head = event.getFaceOffsetPos();
        BlockPos pushTarget = head.relative(event.getDirection());
        if (isMineProtected(nodes, head) || isMineProtected(nodes, pushTarget)) {
            event.setCanceled(true);
            return;
        }
        var helper = event.getStructureHelper();
        if (helper != null && helper.resolve()) {
            var pushDir = helper.getPushDirection();
            for (BlockPos p : helper.getToPush()) {
                if (isMineProtected(nodes, p) || isMineProtected(nodes, p.relative(pushDir))) {
                    event.setCanceled(true);
                    return;
                }
            }
            for (BlockPos p : helper.getToDestroy()) {
                if (isMineProtected(nodes, p)) {
                    event.setCanceled(true);
                    return;
                }
            }
        }
    }

    private static boolean isMineProtected(List<DefenseStore.MinefieldNode> nodes, BlockPos pos) {
        if (pos == null) return false;
        int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
        for (DefenseStore.MinefieldNode n : nodes) {
            if (bx == n.x && bz == n.z && (by == n.y || by == n.y - 1)) return true;
        }
        return false;
    }
}
