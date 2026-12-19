package com.starfall.bastion.defense;

import com.atsuishio.superbwarfare.data.gun.DefaultGunData;
import com.atsuishio.superbwarfare.data.gun.GunData;
import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.logistics.VehicleHooks;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime manager for:
 * 1) B1 AE2 Central Storage core (`ae2_logistics_center`):
 *    - Grid-powered FE/AE injection (offline on blackout), tier-scaled cells (never overwriting player cells),
 *      anti-break/anti-steal protection on AE2 core blocks while allowing ME Terminal access, ZERO wireless ore pool.
 * 2) Helipad Service (`airpad_radar`):
 *    - While powered: FREE energy/fuel refill, PAID hull repair & PAID onboard weapon rearm from team treasury.
 */
public final class Ae2AndHelipadService {
    private static final Set<String> PROTECTED_AE2_BLOCKS = Set.of(
            "controller", "drive", "energy_cell", "dense_energy_cell",
            "energy_acceptor", "glass_cable", "covered_cable", "dense_covered_cable",
            "smart_cable", "dense_smart_cable", "interface", "pattern_provider",
            "molecular_assembler", "crafting_unit", "16k_crafting_storage",
            "64k_crafting_storage", "crafting_accelerator", "crafting_monitor"
    );
    private static final Map<UUID, Long> LAST_FUNDS_WARN_TICK = new ConcurrentHashMap<>();

    private Ae2AndHelipadService() {}

    public static void resetRuntime() {
        LAST_FUNDS_WARN_TICK.clear();
    }

    public static void syncFromRegistry(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg) {
        StructureRegistry reg = data.getStructureRegistry();
        DefenseStore store = data.getDefenseStore();

        StructureRegistry.StructureEntry ae2Slot = reg.findBySlot("ae2_logistics_center");
        DefenseStore.Ae2StorageState ae2 = store.getAe2();
        if (ae2Slot != null) {
            int newTier = Math.max(0, Math.min(5, ae2Slot.tier()));
            if (newTier != ae2.logisticsTier) {
                ae2.logisticsTier = newTier;
                ae2.driveLocated = false;
            }
            if (ae2Slot.materialized() && !ae2.driveLocated) {
                locateAe2Drive(ow, ae2Slot, ae2);
            }
        }

        StructureRegistry.StructureEntry padSlot = reg.findBySlot("airpad_radar");
        DefenseStore.HelipadServiceState hp = store.getHelipad();
        if (padSlot != null && padSlot.materialized() && padSlot.tier() >= 1) {
            hp.padX = (padSlot.minX() + padSlot.maxX()) / 2;
            hp.padY = Math.max(padSlot.originY() + 1, padSlot.minY() + 1);
            hp.padZ = (padSlot.minZ() + padSlot.maxZ()) / 2;
            hp.padLocated = true;
        } else {
            hp.padLocated = false;
            hp.online = false;
        }
    }

    private static void locateAe2Drive(ServerLevel ow, StructureRegistry.StructureEntry slot, DefenseStore.Ae2StorageState ae2) {
        int cx = (slot.minX() + slot.maxX()) / 2;
        int cz = (slot.minZ() + slot.maxZ()) / 2;
        if (!ow.isLoaded(new BlockPos(cx, slot.originY(), cz))) return;
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int y = slot.minY(); y <= slot.maxY(); y++) {
            for (int z = slot.minZ(); z <= slot.maxZ(); z++) {
                for (int x = slot.minX(); x <= slot.maxX(); x++) {
                    mp.set(x, y, z);
                    if (!ow.isLoaded(mp)) continue;
                    BlockState st = ow.getBlockState(mp);
                    ResourceLocation key = BuiltInRegistries.BLOCK.getKey(st.getBlock());
                    if (key != null && "ae2".equals(key.getNamespace()) && "drive".equals(key.getPath())) {
                        ae2.driveX = x;
                        ae2.driveY = y;
                        ae2.driveZ = z;
                        ae2.driveLocated = true;
                        return;
                    }
                }
            }
        }
        // Fallback anchor: pick nearest loaded air block strictly inside slot bounds so we never overwrite structure blocks
        int baseY = Math.max(slot.minY(), Math.min(slot.maxY(), Math.max(52, slot.originY() + 1)));
        for (int r = 0; r <= 6; r++) {
            for (int dy = 0; dy <= 6; dy++) {
                int y = Math.min(slot.maxY(), baseY + dy);
                for (int dz = -r; dz <= r; dz++) {
                    for (int dx = -r; dx <= r; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                        int x = cx + dx;
                        int z = cz + dz;
                        if (!slot.contains(x, y, z)) continue;
                        mp.set(x, y, z);
                        if (ow.isLoaded(mp) && ow.getBlockState(mp).isAir()) {
                            ae2.driveX = x;
                            ae2.driveY = y;
                            ae2.driveZ = z;
                            ae2.driveLocated = true;
                            return;
                        }
                    }
                }
            }
        }
        // Fallback unresolved: leave driveLocated=false so tickAe2 won't overwrite solid structure blocks
        ae2.driveX = cx;
        ae2.driveY = baseY;
        ae2.driveZ = cz;
        ae2.driveLocated = false;
    }

    public static void tickAe2(ServerLevel ow, CampaignSavedData data, DefenseConfig cfg, boolean ae2Powered) {
        DefenseStore.Ae2StorageState ae2 = data.getDefenseStore().getAe2();
        StructureRegistry.StructureEntry slot = data.getStructureRegistry().findBySlot("ae2_logistics_center");
        if (slot == null || !slot.materialized()) {
            ae2.online = false;
            return;
        }
        ae2.logisticsTier = Math.max(0, Math.min(5, slot.tier()));
        if (!ae2.driveLocated) {
            locateAe2Drive(ow, slot, ae2);
        }
        ae2.online = ae2Powered && ae2.driveLocated;
        if (!ae2.driveLocated) return;
        BlockPos drivePos = new BlockPos(ae2.driveX, ae2.driveY, ae2.driveZ);
        if (!ow.isLoaded(drivePos)) return;

        // Ensure drive block exists at B1 anchor ONLY if slot is air (never overwrite structure blocks)
        BlockState curState = ow.getBlockState(drivePos);
        if (curState.isAir()) {
            var driveBlk = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse("ae2:drive")).orElse(Blocks.AIR);
            if (driveBlk != Blocks.AIR) {
                ow.setBlock(drivePos, driveBlk.defaultBlockState(), 2);
            }
        }

        // Provision tier-scaled cells ONLY ONCE per tier upgrade (prevents infinite pipe/hopper cell duping!)
        BlockEntity driveBe = ow.getBlockEntity(drivePos);
        if (driveBe != null && ae2.logisticsTier > ae2.provisionedTier) {
            String desiredCellId = cfg.ae2CellItemForTier(ae2.logisticsTier);
            int desiredCount = cfg.ae2CellCountForTier(ae2.logisticsTier);
            Item cellItem = BuiltInRegistries.ITEM.getOptional(ResourceLocation.parse(desiredCellId)).orElse(Items.AIR);
            try {
                Object inv = driveBe.getClass().getMethod("getInternalInventory").invoke(driveBe);
                if (inv != null && cellItem != Items.AIR) {
                    Method sizeM = inv.getClass().getMethod("size");
                    Method getM = inv.getClass().getMethod("getStackInSlot", int.class);
                    Method setM = inv.getClass().getMethod("setItemDirect", int.class, ItemStack.class);
                    int sz = (Integer) sizeM.invoke(inv);
                    int nonEmpty = 0;
                    for (int i = 0; i < sz; i++) {
                        ItemStack st = (ItemStack) getM.invoke(inv, i);
                        if (st != null && !st.isEmpty()) nonEmpty++;
                    }
                    for (int i = 0; i < sz && nonEmpty < desiredCount; i++) {
                        ItemStack st = (ItemStack) getM.invoke(inv, i);
                        if (st == null || st.isEmpty()) {
                            setM.invoke(inv, i, new ItemStack(cellItem, 1));
                            nonEmpty++;
                        }
                    }
                    ae2.installedCells = nonEmpty;
                    ae2.installedCellItemId = desiredCellId;
                    ae2.provisionedTier = ae2.logisticsTier;
                    driveBe.setChanged();
                    data.setDirty();
                }
            } catch (Throwable ignored) {
            }
        }

        // Inject FE into AE2 energy cells / acceptors AND AE2 grid IEnergyService while powered; drain while offline
        long injected = 0L;
        if (driveBe != null) {
            try {
                Object mainNode = driveBe.getClass().getMethod("getMainNode").invoke(driveBe);
                Object grid = mainNode != null ? mainNode.getClass().getMethod("getGrid").invoke(mainNode) : null;
                Object energySvc = grid != null ? grid.getClass().getMethod("getEnergyService").invoke(grid) : null;
                if (energySvc != null) {
                    Class<?> actionableCls = Class.forName("appeng.api.config.Actionable");
                    Object modulate = Enum.valueOf((Class<Enum>) actionableCls, "MODULATE");
                    if (ae2Powered) {
                        double maxStore = (Double) energySvc.getClass().getMethod("getMaxStoredPower").invoke(energySvc);
                        double curStore = (Double) energySvc.getClass().getMethod("getStoredPower").invoke(energySvc);
                        double want = Math.max(400.0, Math.min(8000.0, maxStore - curStore + 400.0));
                        double leftover = (Double) energySvc.getClass().getMethod("injectPower", double.class, actionableCls).invoke(energySvc, want, modulate);
                        injected += Math.max(0L, Math.round(want - leftover));
                    } else {
                        double curStore = (Double) energySvc.getClass().getMethod("getStoredPower").invoke(energySvc);
                        if (curStore > 0.0) {
                            Class<?> powerMultCls = Class.forName("appeng.api.config.PowerMultiplier");
                            Object one = Enum.valueOf((Class<Enum>) powerMultCls, "ONE");
                            energySvc.getClass().getMethod("extractAEPower", double.class, actionableCls, powerMultCls)
                                    .invoke(energySvc, curStore, modulate, one);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
        for (int dy = -2; dy <= 3; dy++) {
            for (int dz = -6; dz <= 6; dz++) {
                for (int dx = -6; dx <= 6; dx++) {
                    mp.set(ae2.driveX + dx, ae2.driveY + dy, ae2.driveZ + dz);
                    if (!ow.isLoaded(mp)) continue;
                    BlockEntity be = ow.getBlockEntity(mp);
                    if (be == null) continue;
                    ResourceLocation k = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(mp).getBlock());
                    if (k == null || !"ae2".equals(k.getNamespace())) continue;
                    IEnergyStorage es = Capabilities.EnergyStorage.BLOCK.getCapability(ow, mp, ow.getBlockState(mp), be, Direction.UP);
                    if (es == null) es = Capabilities.EnergyStorage.BLOCK.getCapability(ow, mp, ow.getBlockState(mp), be, null);
                    if (es != null) {
                        if (ae2Powered && es.canReceive()) {
                            injected += es.receiveEnergy(8000, false);
                        } else if (!ae2Powered && es.canExtract()) {
                            es.extractEnergy(es.getEnergyStored(), false);
                        }
                    }
                }
            }
        }
        ae2.lastEnergyInjectedFe = injected;
    }

    public static int tickHelipad(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, DefenseConfig cfg, boolean helipadPowered) {
        DefenseStore.HelipadServiceState hp = data.getDefenseStore().getHelipad();
        hp.online = helipadPowered && hp.padLocated;
        if (!hp.online) return 0;
        BlockPos padPos = new BlockPos(hp.padX, hp.padY, hp.padZ);
        if (!ow.isLoaded(padPos)) return 0;

        double r = cfg.helipadServiceRadius();
        AABB box = new AABB(hp.padX - r, hp.padY - 3.0, hp.padZ - r, hp.padX + r, hp.padY + 12.0, hp.padZ + r);
        List<VehicleEntity> vehicles = ow.getEntitiesOfClass(VehicleEntity.class, box, Entity::isAlive);
        int serviced = 0;

        for (VehicleEntity ve : vehicles) {
            // Skip AI supply convoys (Phase 3 handles them separately)
            if (ve instanceof com.starfall.bastion.logistics.ConvoyVehicleAccess acc && acc.starfall$isConvoyControlled()) {
                continue;
            }
            if (ve.getTags().contains("starfall_enemy_vehicle")) continue;

            boolean needsRefuel = ve.hasEnergyStorage() && ve.getMaxEnergy() > 0 && ve.getEnergy() < ve.getMaxEnergy();
            boolean needsRepair = ve.getMaxHealth() > 0.0f && ve.getHealth() < ve.getMaxHealth();
            boolean needsRearm = checkVehicleNeedsRearm(ve);
            if (!needsRefuel && !needsRepair && !needsRearm) continue;

            long treasury = data.getLedger().getTeamTreasuryCredits();
            DefenseTargetingLogic.HelipadBillingResult bill = DefenseTargetingLogic.computeHelipadBilling(
                    needsRefuel, needsRepair, needsRearm, treasury, cfg
            );

            boolean didAny = false;
            if (bill.refuelFree()) {
                ve.setEnergy(ve.getMaxEnergy());
                hp.totalRefuels++;
                didAny = true;
            }
            if (bill.repairAllowed()) {
                if (bill.repairCharged() <= 0 || data.getLedger().spendTeamTreasuryCredits(bill.repairCharged())) {
                    float step = (float) Math.max(cfg.helipadRepairHpPerCycle(), ve.getMaxHealth() * cfg.helipadRepairRatioPerCycle());
                    ve.setHealth(Math.min(ve.getMaxHealth(), ve.getHealth() + step));
                    ve.setRepairCoolDown(0);
                    hp.totalRepairs++;
                    hp.totalCreditsCharged += bill.repairCharged();
                    didAny = true;
                }
            }
            if (bill.rearmAllowed()) {
                if (refillVehicleAmmo(ve)) {
                    if (bill.rearmCharged() <= 0 || data.getLedger().spendTeamTreasuryCredits(bill.rearmCharged())) {
                        hp.totalRearms++;
                        hp.totalCreditsCharged += bill.rearmCharged();
                        didAny = true;
                    }
                }
            }
            if (bill.insufficientFunds()) {
                hp.insufficientFundsSkips++;
                data.setDirty();
                notifyInsufficientFundsRateLimited(srv, ow, hp);
            }
            if (didAny) {
                serviced++;
                ow.sendParticles(ParticleTypes.HAPPY_VILLAGER, ve.getX(), ve.getY() + 1.4, ve.getZ(), 6, 0.8, 0.5, 0.8, 0.03);
                ow.sendParticles(ParticleTypes.ELECTRIC_SPARK, ve.getX(), ve.getY() + 1.2, ve.getZ(), 5, 0.6, 0.4, 0.6, 0.04);
                ow.playSound(null, ve.getX(), ve.getY(), ve.getZ(), SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.35f, 1.5f);
                data.setDirty();
            }
        }
        return serviced;
    }

    private static boolean checkVehicleNeedsRearm(VehicleEntity ve) {
        try {
            Map<String, GunData> gmap = ve.getGunDataMap();
            if (gmap == null || gmap.isEmpty()) return false;
            for (GunData gd : gmap.values()) {
                if (gd == null) continue;
                DefaultGunData def = gd.compute();
                int mag = def != null ? def.getMagazine() : 0;
                if (mag > 0 && gd.ammo.get() < mag) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean refillVehicleAmmo(VehicleEntity ve) {
        try {
            Map<String, GunData> gmap = ve.getGunDataMap();
            if (gmap == null || gmap.isEmpty()) return false;
            boolean[] did = {false};
            for (String key : gmap.keySet()) {
                ve.modifyGunData(key, gd -> {
                    DefaultGunData def = gd.compute();
                    int mag = def != null ? def.getMagazine() : 0;
                    if (mag > 0 && gd.ammo.get() < mag) {
                        gd.ammo.set(mag);
                        if (gd.backupAmmoCount.get() < mag * 2) {
                            gd.backupAmmoCount.set(mag * 2);
                        }
                        did[0] = true;
                    }
                });
            }
            return did[0];
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void notifyInsufficientFundsRateLimited(MinecraftServer srv, ServerLevel ow, DefenseStore.HelipadServiceState hp) {
        long now = ow.getGameTime();
        for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
            if (sp.distanceToSqr(hp.padX + 0.5, hp.padY, hp.padZ + 0.5) > 48.0 * 48.0) continue;
            Long last = LAST_FUNDS_WARN_TICK.get(sp.getUUID());
            if (last == null || (now - last) >= 200L) {
                LAST_FUNDS_WARN_TICK.put(sp.getUUID(), now);
                sp.displayClientMessage(Component.literal("§e[停機坪服務] §f團隊金庫不足，補油維持免費，修補／補彈已暫停。"), true);
            }
        }
    }

    // --- Anti-Break & Anti-Steal for B1 AE2 Core (ME Terminals remain usable!) ---

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        Player p = event.getPlayer();
        if (p == null || p.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock());
        if (key == null || !"ae2".equals(key.getNamespace())) return;
        if (!PROTECTED_AE2_BLOCKS.contains(key.getPath())) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        StructureRegistry.StructureEntry slot = data.getStructureRegistry().findBySlot("ae2_logistics_center");
        if (slot != null && slot.contains(event.getPos().getX(), event.getPos().getY(), event.getPos().getZ())) {
            event.setCanceled(true);
            p.displayClientMessage(Component.literal("§b[AE2 核心防護] §fB1 倉儲核心與磁碟機受保護，禁止拆解。"), true);
        }
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(sl.getBlockState(event.getPos()).getBlock());
        if (key == null || !"ae2".equals(key.getNamespace())) return;
        String path = key.getPath();
        // Allow ME Terminals freely for personal storage access; lock all protected B1 AE2 core components from tampering
        if (path.contains("terminal") || path.contains("chest")) return;
        if (PROTECTED_AE2_BLOCKS.contains(path)) {
            StructureRegistry.StructureEntry slot = CampaignSavedData.get(sl).getStructureRegistry().findBySlot("ae2_logistics_center");
            if (slot != null && slot.contains(event.getPos().getX(), event.getPos().getY(), event.getPos().getZ())) {
                event.setCanceled(true);
                event.setCancellationResult(InteractionResult.FAIL);
                sp.displayClientMessage(Component.literal("§b[AE2 核心防護] §f請使用 ME 終端存取物資，禁止操作或抽取系統核心元件。"), true);
            }
        }
    }

    public static void onExplosionDetonate(net.neoforged.neoforge.event.level.ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        StructureRegistry.StructureEntry slot = CampaignSavedData.get(sl).getStructureRegistry().findBySlot("ae2_logistics_center");
        if (slot == null) return;
        var affected = event.getAffectedBlocks();
        if (affected == null || affected.isEmpty()) return;
        affected.removeIf(bp -> {
            if (!slot.contains(bp.getX(), bp.getY(), bp.getZ())) return false;
            ResourceLocation k = BuiltInRegistries.BLOCK.getKey(sl.getBlockState(bp).getBlock());
            return k != null && "ae2".equals(k.getNamespace()) && PROTECTED_AE2_BLOCKS.contains(k.getPath());
        });
    }

    public static void onPistonPre(net.neoforged.neoforge.event.level.PistonEvent.Pre event) {
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        StructureRegistry.StructureEntry slot = CampaignSavedData.get(sl).getStructureRegistry().findBySlot("ae2_logistics_center");
        if (slot == null) return;
        BlockPos head = event.getFaceOffsetPos();
        if (isProtectedAe2Pos(sl, slot, head) || isProtectedAe2Pos(sl, slot, head.relative(event.getDirection()))) {
            event.setCanceled(true);
            return;
        }
        var helper = event.getStructureHelper();
        if (helper != null && helper.resolve()) {
            var dir = helper.getPushDirection();
            for (BlockPos p : helper.getToPush()) {
                if (isProtectedAe2Pos(sl, slot, p) || isProtectedAe2Pos(sl, slot, p.relative(dir))) {
                    event.setCanceled(true);
                    return;
                }
            }
            for (BlockPos p : helper.getToDestroy()) {
                if (isProtectedAe2Pos(sl, slot, p)) {
                    event.setCanceled(true);
                    return;
                }
            }
        }
    }

    private static boolean isProtectedAe2Pos(ServerLevel sl, StructureRegistry.StructureEntry slot, BlockPos pos) {
        if (pos == null || !slot.contains(pos.getX(), pos.getY(), pos.getZ())) return false;
        ResourceLocation k = BuiltInRegistries.BLOCK.getKey(sl.getBlockState(pos).getBlock());
        return k != null && "ae2".equals(k.getNamespace()) && PROTECTED_AE2_BLOCKS.contains(k.getPath());
    }
}
