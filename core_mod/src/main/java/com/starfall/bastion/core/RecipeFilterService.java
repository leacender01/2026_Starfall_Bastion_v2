package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundUpdateRecipesPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.OnDatapackSyncEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java recipe filter & banned-item anti-tamper guard driven by config/starfall/recipe_filters.json.
 */
public final class RecipeFilterService {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallRecipeFilter");
    private static volatile List<RecipeHolder<?>> baselineRecipes = List.of();
    private static volatile int lastRemovedCount = 0;

    private RecipeFilterService() {}

    public static void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        captureBaselineAndApply(server, true);
    }

    public static void onDatapackSync(OnDatapackSyncEvent event) {
        if (event.getPlayer() == null && event.getPlayerList() != null) {
            MinecraftServer server = event.getPlayerList().getServer();
            captureBaselineAndApply(server, true);
        }
    }

    public static int reapplyOnConfigReload(MinecraftServer server) {
        return captureBaselineAndApply(server, false);
    }

    public static int getLastRemovedCount() {
        return lastRemovedCount;
    }

    private static synchronized int captureBaselineAndApply(MinecraftServer server, boolean refreshBaseline) {
        if (server == null) return 0;
        RecipeManager rm = server.getRecipeManager();
        if (refreshBaseline || baselineRecipes.isEmpty()) {
            baselineRecipes = List.copyOf(rm.getRecipes());
        }

        StarfallConfig.RecipeFilterRules rules = StarfallConfig.get().recipeFilters();
        List<RecipeHolder<?>> kept = new ArrayList<>(baselineRecipes.size());
        int removed = 0;
        var registryAccess = server.registryAccess();

        for (RecipeHolder<?> holder : baselineRecipes) {
            String rid = holder.id().toString();
            String outId = "";
            try {
                ItemStack res = holder.value().getResultItem(registryAccess);
                if (res != null && !res.isEmpty()) {
                    ResourceLocation key = BuiltInRegistries.ITEM.getKey(res.getItem());
                    if (key != null) outId = key.toString();
                }
            } catch (Throwable ignored) {
            }
            if (RulePredicates.isRecipeBlocked(rid, outId, rules)) {
                removed++;
            } else {
                kept.add(holder);
            }
        }

        rm.replaceRecipes(kept);
        lastRemovedCount = removed;
        ClientboundUpdateRecipesPacket pkt = new ClientboundUpdateRecipesPacket(kept);
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            sp.connection.send(pkt);
        }
        LOGGER.info("[StarfallBastion] Recipe filter applied: kept={}, removed={}", kept.size(), removed);
        return removed;
    }

    public static boolean isItemBannedForPlayer(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        ResourceLocation key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (key == null) return false;
        return RulePredicates.isPlayerItemBlocked(key.toString(), StarfallConfig.get().recipeFilters());
    }

    public static void onItemCrafted(PlayerEvent.ItemCraftedEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp && isItemBannedForPlayer(event.getCrafting())) {
            if (!sp.isCreative()) {
                event.getCrafting().setCount(0);
                sp.sendSystemMessage(Component.literal("§c[紅線封鎖] §f此裝備或機構僅限系統生成，玩家禁止合成或持有！"));
            }
        }
    }

    public static void onItemPickup(ItemEntityPickupEvent.Pre event) {
        if (event.getPlayer() instanceof ServerPlayer sp && !sp.isCreative()) {
            if (isItemBannedForPlayer(event.getItemEntity().getItem())) {
                event.setCanPickup(TriState.FALSE);
            }
        }
    }

    public static void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp) || sp.isCreative()) return;
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(event.getPlacedBlock().getBlock());
        if (key != null && RulePredicates.isPlayerItemBlocked(key.toString(), StarfallConfig.get().recipeFilters())) {
            event.setCanceled(true);
            sp.sendSystemMessage(Component.literal("§c[紅線封鎖] §f禁止玩家自行放置系統專用方塊或定翼載具！"));
        }
    }

    public static void onRightClickBannedItem(PlayerInteractEvent.RightClickItem event) {
        if (event.getEntity() instanceof ServerPlayer sp && !sp.isCreative()) {
            if (isItemBannedForPlayer(event.getItemStack())) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                sp.sendSystemMessage(Component.literal("§c[紅線封鎖] §f此物品已被系統封印，無法使用！"));
            }
        }
    }

    public static void onRightClickBlockBannedItem(PlayerInteractEvent.RightClickBlock event) {
        if (event.getEntity() instanceof ServerPlayer sp && !sp.isCreative()) {
            if (isItemBannedForPlayer(event.getItemStack())) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                sp.sendSystemMessage(Component.literal("§c[紅線封鎖] §f此物品／工具已被系統封印，禁止對世界方塊使用！"));
            }
        }
    }

    public static void onEntityInteractBannedItem(PlayerInteractEvent.EntityInteract event) {
        if (event.getEntity() instanceof ServerPlayer sp && !sp.isCreative()) {
            if (isItemBannedForPlayer(event.getItemStack())) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                sp.sendSystemMessage(Component.literal("§c[紅線封鎖] §f此物品已被系統封印，禁止對實體使用！"));
            }
        }
    }

    public static void onEntityInteractSpecificBannedItem(PlayerInteractEvent.EntityInteractSpecific event) {
        if (event.getEntity() instanceof ServerPlayer sp && !sp.isCreative()) {
            if (isItemBannedForPlayer(event.getItemStack())) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
                sp.sendSystemMessage(Component.literal("§c[紅線封鎖] §f此物品已被系統封印，禁止對實體使用！"));
            }
        }
    }
}
