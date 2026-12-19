package com.starfall.bastion.logistics;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.AmmoSupplyCrateBlockEntity;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.network.S2CCarryStatePayload;
import com.starfall.bastion.network.S2CVehicleCargoPayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.extensions.IEntityExtension;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.entity.EntityMountEvent;
import net.neoforged.neoforge.event.entity.living.LivingEntityUseItemEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockDropsEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 3 runtime service for two-arm physical crate carrying, truck bed [0..4] load/unload,
 * HQ dock & outpost pad delivery settlement, anti-cheese guards, and strict aircraft heavy-crate ban.
 */
public final class PhysicalCargoCarryService {
    public static final String NBT_BED_CRATES = "starfall_bed_crates";
    public static final String NBT_BED_EPOCH = "starfall_bed_epoch";
    private static final Map<UUID, Long> LAST_TRUCK_INTERACT_TICK = new ConcurrentHashMap<>();
    private static final Set<String> BLOCKED_CARRY_COMMANDS = Set.of(
            "tp", "teleport", "home", "spawn", "warp", "tpa", "tpahere", "kill", "back", "suicide"
    );

    private static int tickCounter = 0;

    private PhysicalCargoCarryService() {}

    public static boolean isCarryingCrate(CampaignSavedData data, UUID playerUuid) {
        return data != null && playerUuid != null && data.getLogisticsStore().getCarriedCrate(playerUuid) != null;
    }

    public static boolean hasAnyHeavyCrateInInventory(Player player) {
        if (player == null) return false;
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            if (VehicleHooks.isHeavyCrateStack(player.getInventory().getItem(i))) {
                return true;
            }
        }
        return false;
    }

    public static void syncPlayerCarryToClients(ServerPlayer carrier, LogisticsStore.CarriedCrateRecord rec) {
        if (carrier == null || carrier.getServer() == null) return;
        S2CCarryStatePayload payload = rec == null
                ? new S2CCarryStatePayload(carrier.getId(), "", 0)
                : new S2CCarryStatePayload(carrier.getId(), rec.crateId(), rec.tier());
        PacketDistributor.sendToAllPlayers(payload);
    }

    public static void syncAllCarryAndVehicleCargoToPlayer(ServerLevel ow, CampaignSavedData data, ServerPlayer sp) {
        if (ow == null || data == null || sp == null) return;
        LogisticsStore store = data.getLogisticsStore();
        for (LogisticsStore.CarriedCrateRecord rec : store.allCarriedCrates()) {
            ServerPlayer carrier = ow.getServer().getPlayerList().getPlayer(rec.playerUuid());
            if (carrier != null) {
                PacketDistributor.sendToPlayer(sp, new S2CCarryStatePayload(carrier.getId(), rec.crateId(), rec.tier()));
            }
        }
        for (Entity e : ow.getAllEntities()) {
            if (e instanceof VehicleEntity && e.isAlive()) {
                List<LogisticsStore.CargoItem> bed = getTruckBedCrates(data, e);
                if (!bed.isEmpty()) {
                    List<String> ids = new ArrayList<>(bed.size());
                    for (var c : bed) ids.add(c.crateId());
                    PacketDistributor.sendToPlayer(sp, new S2CVehicleCargoPayload(e.getId(), ids));
                }
            }
        }
    }

    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        ServerLevel ow = sp.getServer() != null ? sp.getServer().overworld() : null;
        if (ow == null) return;
        syncAllCarryAndVehicleCargoToPlayer(ow, CampaignSavedData.get(ow), sp);
    }

    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        dropCarriedCrateSafe(sp, "離線原地安全卸下貨箱");
    }

    public static void dropCarriedCrateSafe(ServerPlayer sp, String reasonMsg) {
        if (sp == null || sp.getServer() == null) return;
        ServerLevel ow = sp.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        LogisticsStore.CarriedCrateRecord rec = store.removeCarriedCrate(sp.getUUID());
        if (rec == null) return;

        syncPlayerCarryToClients(sp, null);
        sp.removeEffect(MobEffects.MOVEMENT_SLOWDOWN);

        // Always drop as blastproof/fireproof/infinite-lifetime ItemEntity so combat explosions or pad sync never destroy/lose it
        ItemStack st = createCrateItemStack(rec.crateId(), rec.tier(), rec.alloyYield(), rec.sourceOutpostId());
        ItemEntity ie = new ItemEntity(ow, sp.getX(), sp.getY() + 0.3, sp.getZ(), st);
        VehicleHooks.protectSpawnedCrateDrop(ie);
        ow.addFreshEntity(ie);
        data.setDirty();
        if (reasonMsg != null && !reasonMsg.isBlank()) {
            sp.sendSystemMessage(Component.literal("§e[實體貨箱] §f" + reasonMsg));
        }
    }

    public static void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (sp.isSpectator()) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPhase() == CampaignPhase.STAGING) return;
        if (data.getPendingDawnRestoreDay() > 0) {
            if (isCarryingCrate(data, sp.getUUID())) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
            }
            return;
        }
        if (DownedAndRelicManager.isPlayerDowned(sl.getServer(), sp.getUUID())) return;

        LogisticsStore store = data.getLogisticsStore();
        LogisticsStore.CarriedCrateRecord carrying = store.getCarriedCrate(sp.getUUID());
        if (event.getHand() != InteractionHand.MAIN_HAND) {
            // Prevent off-hand Item.useOn from bypassing two-arm carry lock
            if (carrying != null) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
            }
            return;
        }
        BlockPos clickedPos = event.getPos();
        BlockState clickedState = sl.getBlockState(clickedPos);

        // Case 1: Currently carrying a crate -> place or settle at HQ dock / Outpost pad
        if (carrying != null) {
            if (!sp.getMainHandItem().isEmpty()) {
                sp.displayClientMessage(Component.literal("§c[雙手抱箱] §f抱箱期間無法使用手上物品或操作方塊，請切換空手！"), true);
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                return;
            }
            BlockPos placePos = clickedState.canBeReplaced() ? clickedPos : clickedPos.relative(event.getFace());
            if (!sl.getBlockState(placePos).canBeReplaced()) {
                sp.displayClientMessage(Component.literal("§c[實體貨箱] §f目標位置已被方塊佔據，無法放下貨箱。"), true);
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                return;
            }
            if (placePos.getY() < StarfallConfig.get().buildings().minCutY()) {
                sp.displayClientMessage(Component.literal("§c[薄地殼紅線] §f禁止於地殼底線下方放置貨箱。"), true);
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                return;
            }

            if (trySettleDeliveredCrate(sl, data, sp, placePos, carrying.crateId(), carrying.tier(), carrying.alloyYield(), carrying.sourceOutpostId())) {
                store.removeCarriedCrate(sp.getUUID());
                syncPlayerCarryToClients(sp, null);
                sp.removeEffect(MobEffects.MOVEMENT_SLOWDOWN);
                data.setDirty();
                event.setCancellationResult(InteractionResult.CONSUME);
                event.setCanceled(true);
                return;
            }

            // If placing a raw_ore_crate directly back onto an outpost pad slot, append to padOreCrateTiers instead of groundCrates
            if (FleetPolicyLogic.CRATE_RAW_ORE.equals(carrying.crateId())) {
                LogisticsStore.OutpostLogisticsState padOp = findOutpostByExactPadSlot(store, placePos);
                if (padOp != null && padOp.padOreCrateTiers.size() < StarfallConfig.get().logistics().outpostPadMaxCrates()) {
                    padOp.padOreCrateTiers.add(carrying.tier());
                    SupplyConvoyManager.syncOutpostPadBlocks(sl, data, padOp);
                    store.removeCarriedCrate(sp.getUUID());
                    syncPlayerCarryToClients(sp, null);
                    sp.removeEffect(MobEffects.MOVEMENT_SLOWDOWN);
                    sl.playSound(null, placePos, SoundEvents.METAL_PLACE, SoundSource.BLOCKS, 0.8f, 1.0f);
                    data.setDirty();
                    event.setCancellationResult(InteractionResult.CONSUME);
                    event.setCanceled(true);
                    return;
                }
            }

            // If placing an upkeep_supply_crate directly back onto the HQ 3x3 upkeep pad, return it to hq.upkeepCrateStock
            if (FleetPolicyLogic.CRATE_UPKEEP.equals(carrying.crateId())) {
                LogisticsStore.HqLogisticsState hqState = store.getHq();
                if (placePos.getY() == hqState.dockPadY
                        && Math.abs(placePos.getX() - hqState.dockPadX) <= 1
                        && Math.abs(placePos.getZ() - hqState.dockPadZ) <= 1) {
                    hqState.upkeepCrateStock++;
                    SupplyConvoyManager.syncHqUpkeepPadBlocks(sl, data);
                    store.removeCarriedCrate(sp.getUUID());
                    syncPlayerCarryToClients(sp, null);
                    sp.removeEffect(MobEffects.MOVEMENT_SLOWDOWN);
                    sl.playSound(null, placePos, SoundEvents.METAL_PLACE, SoundSource.BLOCKS, 0.8f, 1.0f);
                    data.setDirty();
                    event.setCancellationResult(InteractionResult.CONSUME);
                    event.setCanceled(true);
                    return;
                }
            }

            placeCrateBlockInWorld(
                    sl, data, placePos,
                    carrying.crateId(), carrying.tier(), carrying.alloyYield(), carrying.sourceOutpostId(),
                    Math.max(1, data.getDayNumber())
            );
            store.removeCarriedCrate(sp.getUUID());
            syncPlayerCarryToClients(sp, null);
            sp.removeEffect(MobEffects.MOVEMENT_SLOWDOWN);
            sl.playSound(null, placePos, SoundEvents.METAL_PLACE, SoundSource.BLOCKS, 0.8f, 1.0f);
            data.setDirty();
            event.setCancellationResult(InteractionResult.CONSUME);
            event.setCanceled(true);
            return;
        }

        // Case 2: Empty hand + Shift + Right-Click a carryable crate block -> hoist into two-arm carry
        if (sp.isShiftKeyDown() && sp.getMainHandItem().isEmpty()) {
            ResourceLocation blkKey = BuiltInRegistries.BLOCK.getKey(clickedState.getBlock());
            String crateId = blkKey != null ? blkKey.toString() : "";
            if (!FleetPolicyLogic.isCarryableCrateId(crateId)) return;

            if (FleetPolicyLogic.CRATE_AMMO.equals(crateId)
                    && sl.getBlockEntity(clickedPos) instanceof AmmoSupplyCrateBlockEntity ammoBe
                    && !ammoBe.getLinkedStructureId().isBlank()) {
                return; // Keep Phase 2 emplacement ammo box interactable as an inventory box
            }

            int tier = 1;
            int yield = StarfallConfig.get().logistics().alloyYieldForTier(1);
            String srcOutpost = "";
            if (FleetPolicyLogic.CRATE_RAW_ORE.equals(crateId)
                    && sl.getBlockEntity(clickedPos) instanceof RawOreCrateBlockEntity oreBe) {
                tier = oreBe.getOreTier();
                yield = oreBe.getAlloyYield();
                srcOutpost = oreBe.getSourceOutpostId();
            } else {
                LogisticsStore.GroundCrateRecord gcr = store.getGroundCrate(LogisticsStore.packPos(clickedPos.getX(), clickedPos.getY(), clickedPos.getZ()));
                if (gcr != null) {
                    tier = gcr.tier();
                    yield = gcr.alloyYield();
                    srcOutpost = gcr.sourceOutpostId();
                }
            }

            // Deduct from matching outpost pad buffer OR HQ 3x3 upkeep pad if picked up directly from a pad
            consumeMatchingOutpostPadCrateIfAtPad(store, clickedPos, crateId, tier);
            boolean pickedFromHqUpkeepPad = false;
            if (FleetPolicyLogic.CRATE_UPKEEP.equals(crateId)) {
                LogisticsStore.HqLogisticsState hqState = store.getHq();
                if (clickedPos.getY() == hqState.dockPadY
                        && Math.abs(clickedPos.getX() - hqState.dockPadX) <= 1
                        && Math.abs(clickedPos.getZ() - hqState.dockPadZ) <= 1
                        && hqState.upkeepCrateStock > 0) {
                    hqState.upkeepCrateStock--;
                    pickedFromHqUpkeepPad = true;
                }
            }
            store.removeGroundCrate(LogisticsStore.packPos(clickedPos.getX(), clickedPos.getY(), clickedPos.getZ()));
            sl.setBlock(clickedPos, Blocks.AIR.defaultBlockState(), 3);
            if (pickedFromHqUpkeepPad) {
                SupplyConvoyManager.syncHqUpkeepPadBlocks(sl, data);
            }

            LogisticsStore.CarriedCrateRecord rec = new LogisticsStore.CarriedCrateRecord(
                    sp.getUUID(), crateId, tier, yield, srcOutpost, sl.getGameTime()
            );
            store.setCarriedCrate(rec);
            syncPlayerCarryToClients(sp, rec);
            sl.playSound(null, clickedPos, SoundEvents.METAL_HIT, SoundSource.BLOCKS, 0.8f, 0.9f);
            sp.displayClientMessage(Component.literal("§e[雙手搬運] §f已舉起 " + crateDisplayLabel(crateId, tier) + "（右鍵卡車裝車或右鍵地面放下）"), true);
            data.setDirty();
            event.setCancellationResult(InteractionResult.CONSUME);
            event.setCanceled(true);
        }
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (event.isCanceled() || event.getHand() != InteractionHand.MAIN_HAND) return;
        if (event.getEntity() instanceof ServerPlayer sp && sp.level() instanceof ServerLevel sl && !sl.isClientSide()) {
            CampaignSavedData data = CampaignSavedData.get(sl.getServer().overworld());
            boolean carrying = isCarryingCrate(data, sp.getUUID());
            if (!isTruckInteractTarget(event.getTarget())) {
                if (carrying) {
                    event.setCancellationResult(InteractionResult.FAIL);
                    event.setCanceled(true);
                }
                return;
            }
            if (handleTruckInteraction(sp, event.getTarget(), event.getHand())) {
                LAST_TRUCK_INTERACT_TICK.put(sp.getUUID(), sl.getServer().overworld().getGameTime());
                event.setCancellationResult(InteractionResult.CONSUME);
                event.setCanceled(true);
            }
        }
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (event.isCanceled() || event.getHand() != InteractionHand.MAIN_HAND) return;
        if (event.getEntity() instanceof ServerPlayer sp && sp.level() instanceof ServerLevel sl && !sl.isClientSide()) {
            CampaignSavedData data = CampaignSavedData.get(sl.getServer().overworld());
            boolean carrying = isCarryingCrate(data, sp.getUUID());
            if (!isTruckInteractTarget(event.getTarget())) {
                if (carrying) {
                    event.setCancellationResult(InteractionResult.FAIL);
                    event.setCanceled(true);
                }
                return;
            }
            long now = sl.getServer().overworld().getGameTime();
            Long prev = LAST_TRUCK_INTERACT_TICK.get(sp.getUUID());
            if (prev != null && prev == now) {
                event.setCancellationResult(InteractionResult.CONSUME);
                event.setCanceled(true);
                return;
            }
            if (handleTruckInteraction(sp, event.getTarget(), event.getHand())) {
                LAST_TRUCK_INTERACT_TICK.put(sp.getUUID(), now);
                event.setCancellationResult(InteractionResult.CONSUME);
                event.setCanceled(true);
            }
        }
    }

    private static boolean isTruckInteractTarget(Entity target) {
        if (target == null || !target.isAlive() || VehicleHooks.isAircraft(target)) return false;
        ResourceLocation typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
        String typeId = typeKey != null ? typeKey.toString() : "";
        return FleetPolicyLogic.isCargoTruckEntityId(typeId) || SupplyConvoyManager.isConvoyVehicle(target);
    }

    private static boolean handleTruckInteraction(Player player, Entity target, InteractionHand hand) {
        if (hand != InteractionHand.MAIN_HAND) return false;
        if (!(player instanceof ServerPlayer sp)) return false;
        if (!(sp.level() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return false;
        if (target == null || !target.isAlive()) return false;
        if (DownedAndRelicManager.isPlayerDowned(sl.getServer(), sp.getUUID())) return false;

        ResourceLocation typeKey = BuiltInRegistries.ENTITY_TYPE.getKey(target.getType());
        String typeId = typeKey != null ? typeKey.toString() : "";
        boolean isTruck = FleetPolicyLogic.isCargoTruckEntityId(typeId) || SupplyConvoyManager.isConvoyVehicle(target);
        if (!isTruck) return false;
        if (VehicleHooks.isAircraft(target)) return false;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPendingDawnRestoreDay() > 0) {
            sp.displayClientMessage(Component.literal("§e[黎明回溯中] §f系統正在執行還原，暫停裝卸貨箱。"), true);
            return true;
        }
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        LogisticsStore.CarriedCrateRecord carrying = store.getCarriedCrate(sp.getUUID());

        if (carrying != null) {
            if (SupplyConvoyManager.isConvoyVehicle(target)) {
                sp.displayClientMessage(Component.literal("§e[自動補給車隊] §fAI 補給車隊貨斗為自動調度專用，請改用自駕運輸卡車或 HQ 卸貨碼頭！"), true);
                return true;
            }
            List<LogisticsStore.CargoItem> bed = new ArrayList<>(getTruckBedCrates(data, target));
            if (bed.size() >= cfg.convoyTruckCapacity()) {
                sp.displayClientMessage(Component.literal("§c[車斗已滿] §f此卡車車斗已達上限 " + cfg.convoyTruckCapacity() + " 箱！"), true);
                return true;
            }
            bed.add(new LogisticsStore.CargoItem(carrying.crateId(), carrying.tier(), carrying.alloyYield(), carrying.sourceOutpostId()));
            setTruckBedCrates(sl, data, target, bed);
            store.removeCarriedCrate(sp.getUUID());
            syncPlayerCarryToClients(sp, null);
            sp.removeEffect(MobEffects.MOVEMENT_SLOWDOWN);
            sl.playSound(null, target.blockPosition(), SoundEvents.IRON_DOOR_CLOSE, SoundSource.NEUTRAL, 0.8f, 1.1f);
            sp.displayClientMessage(Component.literal(String.format(
                    "§a[裝車完成] §f已裝入 %s（車斗 %d/%d 箱）",
                    crateDisplayLabel(carrying.crateId(), carrying.tier()), bed.size(), cfg.convoyTruckCapacity()
            )), true);
            data.setDirty();
            return true;
        }

        if (sp.isShiftKeyDown() && sp.getMainHandItem().isEmpty()) {
            List<LogisticsStore.CargoItem> bed = new ArrayList<>(getTruckBedCrates(data, target));
            if (bed.isEmpty()) return false;
            LogisticsStore.CargoItem popped = bed.remove(bed.size() - 1);
            setTruckBedCrates(sl, data, target, bed);
            LogisticsStore.CarriedCrateRecord rec = new LogisticsStore.CarriedCrateRecord(
                    sp.getUUID(), popped.crateId(), popped.tier(), popped.alloyYield(), popped.sourceOutpostId(), sl.getGameTime()
            );
            store.setCarriedCrate(rec);
            syncPlayerCarryToClients(sp, rec);
            sl.playSound(null, target.blockPosition(), SoundEvents.IRON_DOOR_OPEN, SoundSource.NEUTRAL, 0.8f, 0.9f);
            sp.displayClientMessage(Component.literal(String.format(
                    "§e[卸車搬運] §f已從車斗取出 %s（剩餘 %d/%d 箱）",
                    crateDisplayLabel(popped.crateId(), popped.tier()), bed.size(), cfg.convoyTruckCapacity()
            )), true);
            data.setDirty();
            return true;
        }
        return false;
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        BlockPos pos = event.getPos();
        ResourceLocation blkKey = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock());
        String crateId = blkKey != null ? blkKey.toString() : "";
        if (!FleetPolicyLogic.isCarryableCrateId(crateId)) return;

        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPendingDawnRestoreDay() > 0) {
            event.setCanceled(true);
            return;
        }
        LogisticsStore store = data.getLogisticsStore();
        int tier = 1;
        if (sl.getBlockEntity(pos) instanceof RawOreCrateBlockEntity oreBe) {
            tier = oreBe.getOreTier();
        }
        consumeMatchingOutpostPadCrateIfAtPad(store, pos, crateId, tier);
        store.removeGroundCrate(LogisticsStore.packPos(pos.getX(), pos.getY(), pos.getZ()));
        data.setDirty();
    }

    public static void onBlockDrops(BlockDropsEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        if (event.getState().is(StarfallRegistry.RAW_ORE_CRATE.get())
                && event.getBlockEntity() instanceof RawOreCrateBlockEntity oreBe) {
            event.getDrops().clear();
            ItemEntity ie = new ItemEntity(sl, event.getPos().getX() + 0.5, event.getPos().getY() + 0.5, event.getPos().getZ() + 0.5, oreBe.toItemStack());
            VehicleHooks.protectSpawnedCrateDrop(ie);
            event.getDrops().add(ie);
            return;
        }
        ResourceLocation blkKey = BuiltInRegistries.BLOCK.getKey(event.getState().getBlock());
        String crateId = blkKey != null ? blkKey.toString() : "";
        if (FleetPolicyLogic.isCarryableCrateId(crateId)) {
            if (event.getBlockEntity() instanceof AmmoSupplyCrateBlockEntity ammoBe && !ammoBe.getLinkedStructureId().isBlank()) {
                return;
            }
            if (event.getDrops().isEmpty()) {
                ItemStack st = new ItemStack(event.getState().getBlock());
                if (!st.isEmpty()) {
                    ItemEntity ie = new ItemEntity(sl, event.getPos().getX() + 0.5, event.getPos().getY() + 0.5, event.getPos().getZ() + 0.5, st);
                    VehicleHooks.protectSpawnedCrateDrop(ie);
                    event.getDrops().add(ie);
                }
            } else {
                for (ItemEntity ie : event.getDrops()) {
                    VehicleHooks.protectSpawnedCrateDrop(ie);
                }
            }
        }
    }

    public static void onBlockPlacedManual(BlockEvent.EntityPlaceEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getLevel() instanceof ServerLevel sl) || sl != sl.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(sl);
        if (data.getPendingDawnRestoreDay() > 0) return;
        ResourceLocation blkKey = BuiltInRegistries.BLOCK.getKey(event.getPlacedBlock().getBlock());
        String crateId = blkKey != null ? blkKey.toString() : "";
        if (!FleetPolicyLogic.isCarryableCrateId(crateId)) return;

        BlockPos pos = event.getPos();
        int tier = 1;
        int yield = StarfallConfig.get().logistics().alloyYieldForTier(1);
        String srcOutpost = "";
        if (sl.getBlockEntity(pos) instanceof RawOreCrateBlockEntity oreBe) {
            tier = oreBe.getOreTier();
            yield = oreBe.getAlloyYield();
            srcOutpost = oreBe.getSourceOutpostId();
        }
        ServerPlayer placer = event.getEntity() instanceof ServerPlayer sp ? sp : null;
        if (trySettleDeliveredCrate(sl, data, placer, pos, crateId, tier, yield, srcOutpost)) {
            sl.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            data.setDirty();
            return;
        }
        // If manually placed directly into an open outpost pad slot, push into padOreCrateTiers so syncOutpostPadBlocks keeps it
        if (FleetPolicyLogic.CRATE_RAW_ORE.equals(crateId)) {
            LogisticsStore.OutpostLogisticsState padOp = findOutpostByExactPadSlot(data.getLogisticsStore(), pos);
            if (padOp != null && padOp.padOreCrateTiers.size() < StarfallConfig.get().logistics().outpostPadMaxCrates()) {
                padOp.padOreCrateTiers.add(tier);
                data.setDirty();
                return;
            }
        }
        data.getLogisticsStore().putGroundCrate(new LogisticsStore.GroundCrateRecord(
                LogisticsStore.packPos(pos.getX(), pos.getY(), pos.getZ()),
                pos.getX(), pos.getY(), pos.getZ(),
                crateId, tier, yield, srcOutpost, Math.max(1, data.getDayNumber())
        ));
        data.setDirty();
    }

    public static void onBlockPlaceCarryGuard(BlockEvent.EntityPlaceEvent event) {
        if (event.isCanceled()) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(event.getLevel() instanceof ServerLevel sl)) return;
        CampaignSavedData data = CampaignSavedData.get(sl.getServer().overworld());
        if (isCarryingCrate(data, sp.getUUID())) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[雙手抱箱] §f搬運貨箱期間禁止使用物品放置方塊！"), true);
        }
    }

    public static void onRightClickItemCarryGuard(PlayerInteractEvent.RightClickItem event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (isCarryingCrate(data, sp.getUUID())) {
            event.setCancellationResult(InteractionResult.FAIL);
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[雙手抱箱] §f搬運貨箱期間禁止開火或使用物品，請切換空手放下或裝車！"), true);
        }
    }

    public static void onUseItemCarryGuard(LivingEntityUseItemEvent.Start event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (isCarryingCrate(data, sp.getUUID())) {
            event.setCanceled(true);
        }
    }

    public static void onItemPickupDawnGuard(ItemEntityPickupEvent.Pre event) {
        if (!(event.getPlayer() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel sl)) return;
        CampaignSavedData data = CampaignSavedData.get(sl.getServer().overworld());
        if (data.getPendingDawnRestoreDay() > 0
                && event.getItemEntity().getTags().contains("starfall_strategic_crate")) {
            event.setCanPickup(TriState.FALSE);
        }
    }

    public static void onStartTracking(PlayerEvent.StartTracking event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (!(sp.level() instanceof ServerLevel sl)) return;
        ServerLevel ow = sl.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        Entity target = event.getTarget();
        if (target instanceof VehicleEntity) {
            List<LogisticsStore.CargoItem> bed = getTruckBedCrates(data, target);
            List<String> ids = new ArrayList<>(bed.size());
            for (var c : bed) ids.add(c.crateId());
            PacketDistributor.sendToPlayer(sp, new S2CVehicleCargoPayload(target.getId(), ids));
        } else if (target instanceof ServerPlayer trackedSp) {
            LogisticsStore.CarriedCrateRecord rec = data.getLogisticsStore().getCarriedCrate(trackedSp.getUUID());
            if (rec != null) {
                PacketDistributor.sendToPlayer(sp, new S2CCarryStatePayload(trackedSp.getId(), rec.crateId(), rec.tier()));
            } else {
                PacketDistributor.sendToPlayer(sp, new S2CCarryStatePayload(trackedSp.getId(), "", 0));
            }
        }
    }

    public static void onAttackEntity(AttackEntityEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (isCarryingCrate(data, sp.getUUID())) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[雙手抱箱] §f搬運貨箱期間無法攻擊，請先放下或裝車！"), true);
        }
    }

    public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (isCarryingCrate(data, sp.getUUID())) {
            event.setCanceled(true);
        }
    }

    public static void onCommand(CommandEvent event) {
        if (!(event.getParseResults().getContext().getSource().getEntity() instanceof ServerPlayer sp)) return;
        if (sp.hasPermissions(2) && sp.isCreative()) return;
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (!isCarryingCrate(data, sp.getUUID())) return;

        String raw = event.getParseResults().getReader().getString().trim().toLowerCase(Locale.ROOT);
        if (raw.startsWith("/")) raw = raw.substring(1);
        String root = raw.split("\\s+")[0];
        if (BLOCKED_CARRY_COMMANDS.contains(root)) {
            event.setCanceled(true);
            sp.sendSystemMessage(Component.literal("§c[嚴禁無線傳送運礦] §f雙手搬運重型貨箱期間禁止使用傳送或自殺指令！"));
        }
    }

    public static void onEntityMount(EntityMountEvent event) {
        if (!event.isMounting()) return;
        if (!(event.getEntityMounting() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;

        Entity mount = event.getEntityBeingMounted();
        CampaignSavedData data = CampaignSavedData.get(sp.getServer().overworld());
        if (isCarryingCrate(data, sp.getUUID())) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[雙手抱箱] §f搬運貨箱期間禁止搭乘載具，請先將貨箱裝入車斗或放下！"), true);
            return;
        }
        if (VehicleHooks.isAircraft(mount) && hasAnyHeavyCrateInInventory(sp)) {
            event.setCanceled(true);
            sp.displayClientMessage(Component.literal("§c[重貨箱禁飛] §f背包帶有重型貨箱（原礦／合金／補給／工兵陣地箱），禁止搭乘飛行載具！"), true);
        }
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsConfig cfg = StarfallConfig.get().logistics();

        for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
            LogisticsStore.CarriedCrateRecord rec = data.getLogisticsStore().getCarriedCrate(sp.getUUID());
            if (rec != null) {
                sp.setSprinting(false);
                sp.addEffect(new MobEffectInstance(
                        MobEffects.MOVEMENT_SLOWDOWN, 25, cfg.heavyCarrySlownessAmplifier(), false, false, true
                ));
                if (sp.isPassenger()) {
                    sp.stopRiding();
                    dropCarriedCrateSafe(sp, "禁止帶箱乘車，已原地安全卸下貨箱");
                }
            } else if (sp.isPassenger() && VehicleHooks.isAircraft(sp.getVehicle()) && hasAnyHeavyCrateInInventory(sp)) {
                sp.stopRiding();
                sp.displayClientMessage(Component.literal("§c[重貨箱禁飛] §f偵測到機上玩家背包持有重型貨箱，已強制離機！"), true);
            }
        }

        tickCounter++;
        if (tickCounter >= 10) {
            tickCounter = 0;
            for (Entity e : ow.getAllEntities()) {
                if (e instanceof VehicleEntity ve && e.isAlive() && VehicleHooks.isAircraft(ve)) {
                    ejectHeavyCratesFromAircraft(ow, ve);
                }
            }
        }
    }

    private static void ejectHeavyCratesFromAircraft(ServerLevel ow, VehicleEntity aircraft) {
        int size = aircraft.getContainerSize();
        for (int i = 0; i < size; i++) {
            ItemStack st = aircraft.getItem(i);
            if (VehicleHooks.isHeavyCrateStack(st)) {
                ItemStack copy = st.copy();
                aircraft.setItem(i, ItemStack.EMPTY);
                ItemEntity ie = new ItemEntity(ow, aircraft.getX(), aircraft.getY() + 0.5, aircraft.getZ(), copy);
                VehicleHooks.protectSpawnedCrateDrop(ie);
                ow.addFreshEntity(ie);
                for (Entity pass : aircraft.getPassengers()) {
                    if (pass instanceof ServerPlayer sp) {
                        sp.displayClientMessage(Component.literal("§c[重貨箱禁飛] §f飛行載具禁止搭載重型貨箱，已自動彈出至地面！"), true);
                    }
                }
            }
        }
    }

    public static List<LogisticsStore.CargoItem> getTruckBedCrates(CampaignSavedData data, Entity vehicle) {
        if (vehicle == null) return List.of();
        if (data != null) {
            LogisticsStore.ConvoyMissionRecord convoy = data.getLogisticsStore().findConvoyByVehicleUuid(vehicle.getUUID().toString());
            if (convoy != null) {
                return List.copyOf(convoy.cargo);
            }
        }
        CompoundTag pd = ((IEntityExtension) vehicle).getPersistentData();
        if (!pd.contains(NBT_BED_CRATES, Tag.TAG_LIST)) return List.of();
        ListTag list = pd.getList(NBT_BED_CRATES, Tag.TAG_COMPOUND);
        List<LogisticsStore.CargoItem> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            CompoundTag t = list.getCompound(i);
            String cid = t.getString("id");
            if (cid == null || cid.isBlank()) continue;
            out.add(new LogisticsStore.CargoItem(cid, t.getInt("tier"), t.getInt("yield"), t.getString("src")));
        }
        return out;
    }

    public static void setTruckBedCrates(ServerLevel level, CampaignSavedData data, Entity vehicle, List<LogisticsStore.CargoItem> crates) {
        if (vehicle == null) return;
        List<LogisticsStore.CargoItem> safe = crates == null ? List.of() : List.copyOf(crates);
        if (data != null) {
            LogisticsStore.ConvoyMissionRecord convoy = data.getLogisticsStore().findConvoyByVehicleUuid(vehicle.getUUID().toString());
            if (convoy != null) {
                convoy.cargo.clear();
                convoy.cargo.addAll(safe);
                data.setDirty();
            }
            LogisticsStore.PlayerFleetVehicleRecord fleetRec = data.getLogisticsStore().getFleetVehicle(vehicle.getUUID());
            if (fleetRec != null) {
                fleetRec.bedCrates.clear();
                fleetRec.bedCrates.addAll(safe);
                data.setDirty();
            }
        }
        CompoundTag pd = ((IEntityExtension) vehicle).getPersistentData();
        ListTag list = new ListTag();
        List<String> visualIds = new ArrayList<>(safe.size());
        for (LogisticsStore.CargoItem ci : safe) {
            CompoundTag t = new CompoundTag();
            t.putString("id", ci.crateId());
            t.putInt("tier", ci.tier());
            t.putInt("yield", ci.alloyYield());
            t.putString("src", ci.sourceOutpostId() == null ? "" : ci.sourceOutpostId());
            list.add(t);
            visualIds.add(ci.crateId());
        }
        pd.put(NBT_BED_CRATES, list);
        if (data != null) {
            pd.putLong(NBT_BED_EPOCH, data.getLogisticsRollbackEpoch());
        }
        if (level != null && !level.isClientSide()) {
            PacketDistributor.sendToAllPlayers(new S2CVehicleCargoPayload(vehicle.getId(), visualIds));
        }
    }

    public static int getVehicleTotalHeavyCrateCount(CampaignSavedData data, Entity vehicle) {
        if (vehicle == null) return 0;
        int count = getTruckBedCrates(data, vehicle).size();
        if (vehicle instanceof VehicleEntity ve) {
            int size = ve.getContainerSize();
            for (int i = 0; i < size; i++) {
                ItemStack st = ve.getItem(i);
                if (VehicleHooks.isHeavyCrateStack(st)) {
                    count += st.getCount();
                }
            }
        }
        return count;
    }

    public static List<ItemStack> drainVehicleBedCratesAsItemStacks(ServerLevel level, CampaignSavedData data, Entity vehicle) {
        List<LogisticsStore.CargoItem> bed = getTruckBedCrates(data, vehicle);
        if (bed.isEmpty()) return List.of();
        List<ItemStack> stacks = new ArrayList<>(bed.size());
        for (LogisticsStore.CargoItem ci : bed) {
            stacks.add(createCrateItemStack(ci.crateId(), ci.tier(), ci.alloyYield(), ci.sourceOutpostId()));
        }
        setTruckBedCrates(level, data, vehicle, List.of());
        return stacks;
    }

    public static boolean trySettleDeliveredCrate(
            ServerLevel level,
            CampaignSavedData data,
            ServerPlayer player,
            BlockPos pos,
            String crateId,
            int tier,
            int yield,
            String sourceOutpostId
    ) {
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        LogisticsStore.HqLogisticsState hq = store.getHq();
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry logSlot = reg.findBySlot("ae2_logistics_center");

        // 1. Raw Ore Crate delivered to HQ Logistics Center dock -> enqueue refinery (require both XZ & Y bounds)
        if (FleetPolicyLogic.CRATE_RAW_ORE.equals(crateId)) {
            boolean nearDockY = Math.abs(pos.getY() - hq.dockY) <= 5
                    || (logSlot != null && pos.getY() >= logSlot.originY() - 1 && pos.getY() <= logSlot.originY() + 10);
            boolean atDock = nearDockY && (Math.hypot(pos.getX() + 0.5 - (hq.dockX + 0.5), pos.getZ() + 0.5 - (hq.dockZ + 0.5)) <= 7.5
                    || Math.hypot(pos.getX() + 0.5 - (hq.dockPadX + 0.5), pos.getZ() + 0.5 - (hq.dockPadZ + 0.5)) <= 6.5
                    || Math.hypot(pos.getX() + 0.5 - hq.dockBayX, pos.getZ() + 0.5 - hq.dockBayZ) <= 6.5
                    || (logSlot != null && logSlot.containsXZ(pos.getX(), pos.getZ())));
            if (atDock) {
                int logTier = logSlot != null ? logSlot.tier() : 0;
                LogisticsStore.RefineryJob job = OutpostLogisticsLogic.enqueueRawOreRefining(store, tier, yield, logTier, cfg);
                level.playSound(null, pos, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.7f, 1.15f);
                if (player != null) {
                    player.displayClientMessage(Component.literal(String.format(
                            "§a[基地精煉入列] §fT%d 原礦貨箱已送達物流中心！預計 %ds 後產出 §e%d 精煉合金錠§f。",
                            job.oreTier(), job.totalTicks() / 20, job.alloyYield()
                    )), false);
                }
                return true;
            }
        }

        // 2. Upkeep Supply Crate delivered to a friendly outpost pad -> replenish outpost upkeep
        if (FleetPolicyLogic.CRATE_UPKEEP.equals(crateId)) {
            for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
                if (!op.friendly) continue;
                boolean nearPadY = Math.abs(pos.getY() - op.padY) <= 4;
                boolean atPad = nearPadY && (Math.hypot(pos.getX() + 0.5 - (op.padX + 0.5), pos.getZ() + 0.5 - (op.padZ + 0.5)) <= 8.5
                        || Math.hypot(pos.getX() + 0.5 - op.bayX, pos.getZ() + 0.5 - op.bayZ) <= 8.5);
                if (atPad) {
                    double restored = OutpostLogisticsLogic.deliverUpkeepToOutpost(store, op.outpostId, cfg);
                    level.playSound(null, pos, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.BLOCKS, 0.8f, 1.1f);
                    if (player != null) {
                        player.displayClientMessage(Component.literal(String.format(
                                "§a[哨站維護補給] §f%s 已補充維護時間（目前 %.0f/%.0fs）！",
                                op.outpostId, restored, (double) cfg.outpostUpkeepMaxSeconds()
                        )), false);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    public static void placeCrateBlockInWorld(
            ServerLevel level,
            CampaignSavedData data,
            BlockPos pos,
            String crateId,
            int tier,
            int yield,
            String sourceOutpostId,
            int day
    ) {
        Block block = resolveBlock(crateId);
        level.setBlock(pos, block.defaultBlockState(), 3);
        if (block == StarfallRegistry.RAW_ORE_CRATE.get()
                && level.getBlockEntity(pos) instanceof RawOreCrateBlockEntity oreBe) {
            oreBe.configure(tier, yield, sourceOutpostId);
        }
        data.getLogisticsStore().putGroundCrate(new LogisticsStore.GroundCrateRecord(
                LogisticsStore.packPos(pos.getX(), pos.getY(), pos.getZ()),
                pos.getX(), pos.getY(), pos.getZ(),
                crateId, tier, yield, sourceOutpostId == null ? "" : sourceOutpostId, day
        ));
    }

    public static ItemStack createCrateItemStack(String crateId, int tier, int yield, String sourceOutpostId) {
        ResourceLocation rl = ResourceLocation.tryParse(crateId);
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) {
            return new ItemStack(StarfallRegistry.RAW_ORE_CRATE.get());
        }
        ItemStack stack = new ItemStack(BuiltInRegistries.ITEM.get(rl));
        if (FleetPolicyLogic.CRATE_RAW_ORE.equals(crateId)) {
            CompoundTag tag = new CompoundTag();
            int clampedTier = Math.max(1, Math.min(5, tier));
            int safeYield = yield > 0 ? yield : StarfallConfig.get().logistics().alloyYieldForTier(clampedTier);
            tag.putInt(RawOreCrateBlockEntity.TAG_TIER, clampedTier);
            tag.putInt(RawOreCrateBlockEntity.TAG_YIELD, safeYield);
            if (sourceOutpostId != null && !sourceOutpostId.isBlank()) {
                tag.putString(RawOreCrateBlockEntity.TAG_OUTPOST, sourceOutpostId);
            }
            stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        }
        return stack;
    }

    private static Block resolveBlock(String crateId) {
        ResourceLocation rl = ResourceLocation.tryParse(crateId);
        if (rl != null && BuiltInRegistries.BLOCK.containsKey(rl)) {
            Block b = BuiltInRegistries.BLOCK.get(rl);
            if (b != Blocks.AIR) return b;
        }
        return StarfallRegistry.RAW_ORE_CRATE.get();
    }

    private static BlockPos findSafePlacePos(ServerLevel level, BlockPos center) {
        if (level.getBlockState(center).canBeReplaced() && center.getY() >= 50) return center;
        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    for (int dy = 0; dy <= 1; dy++) {
                        BlockPos cand = center.offset(dx, dy, dz);
                        if (cand.getY() >= 50 && level.getBlockState(cand).canBeReplaced()) {
                            return cand;
                        }
                    }
                }
            }
        }
        return null;
    }

    public static LogisticsStore.OutpostLogisticsState findOutpostByExactPadSlot(LogisticsStore store, BlockPos pos) {
        if (store == null || pos == null) return null;
        int maxSlots = StarfallConfig.get().logistics().outpostPadMaxCrates();
        int maxDz = Math.max(0, ((maxSlots - 1) / 3) - 1);
        for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
            if (pos.getY() == op.padY
                    && pos.getX() >= op.padX - 1 && pos.getX() <= op.padX + 1
                    && pos.getZ() >= op.padZ - 1 && pos.getZ() <= op.padZ + maxDz) {
                return op;
            }
        }
        return null;
    }

    public static void consumeMatchingOutpostPadCrateIfAtPad(LogisticsStore store, BlockPos pos, String crateId, int tier) {
        if (!FleetPolicyLogic.CRATE_RAW_ORE.equals(crateId)) return;
        LogisticsStore.OutpostLogisticsState op = findOutpostByExactPadSlot(store, pos);
        if (op != null) {
            int idx = op.padOreCrateTiers.indexOf(tier);
            if (idx >= 0) {
                op.padOreCrateTiers.remove(idx);
            } else if (!op.padOreCrateTiers.isEmpty()) {
                op.padOreCrateTiers.remove(0);
            }
        }
    }

    public static String crateDisplayLabel(String crateId, int tier) {
        if (FleetPolicyLogic.CRATE_RAW_ORE.equals(crateId)) return "T" + Math.max(1, tier) + " 原礦貨箱";
        if (FleetPolicyLogic.CRATE_ALLOY.equals(crateId)) return "精煉合金貨箱";
        if (FleetPolicyLogic.CRATE_UPKEEP.equals(crateId)) return "哨站維護補給箱";
        if (FleetPolicyLogic.CRATE_AMMO.equals(crateId)) return "軍需彈藥補給箱";
        if (FleetPolicyLogic.CRATE_MEDICAL.equals(crateId)) return "戰地醫療補給箱";
        return crateId;
    }
}
