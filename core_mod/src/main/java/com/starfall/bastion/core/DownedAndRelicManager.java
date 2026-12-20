package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.logistics.PhysicalCargoCarryService;
import com.starfall.bastion.network.SyncDownedStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.common.util.TriState;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pure-Java 75s downed crawl, 0-cost teammate/AI-medic revive, Shift-carry,
 * solo emergency self-revive injector, and indestructible Foxhole Relic Crate respawn (zero day rollback).
 */
public final class DownedAndRelicManager {
    private static final ResourceLocation DOWNED_SLOW_ID =
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "downed_crawl_slow");

    private static final Set<UUID> FINALIZING_DEATH = new HashSet<>();
    private static final Map<UUID, Integer> LAST_TEAMMATE_INTERACT_TICK = new HashMap<>();
    private static final Map<UUID, Integer> LAST_SELF_REVIVE_TICK = new HashMap<>();
    private static volatile MinecraftServer activeServer = null;
    private static int partyWipeGraceTicks = 0;

    private DownedAndRelicManager() {}

    public static void onServerStarted(ServerStartedEvent event) {
        activeServer = event.getServer();
        FINALIZING_DEATH.clear();
        LAST_TEAMMATE_INTERACT_TICK.clear();
        LAST_SELF_REVIVE_TICK.clear();
        partyWipeGraceTicks = 0;
    }

    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        syncAllClients(server, CampaignSavedData.get(server.overworld()));
        if (!isPlayerDowned(server, sp.getUUID())) {
            cleanupRevivedPlayerAttributes(sp);
        }
    }

    public static void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        LAST_TEAMMATE_INTERACT_TICK.remove(sp.getUUID());
        LAST_SELF_REVIVE_TICK.remove(sp.getUUID());
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        if (data.getDownedLogic().dropCarriedBy(sp.getUUID()) != null) {
            data.setDirty();
        }
    }

    public static boolean isPlayerDownedServer(UUID playerUuid) {
        MinecraftServer srv = activeServer;
        if (srv == null || playerUuid == null) return false;
        return CampaignSavedData.get(srv.overworld()).getDownedLogic().isDowned(playerUuid);
    }

    public static boolean isPlayerDowned(MinecraftServer server, UUID playerUuid) {
        if (server == null || playerUuid == null) return false;
        return CampaignSavedData.get(server.overworld()).getDownedLogic().isDowned(playerUuid);
    }

    public static void onLivingDeath(LivingDeathEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide() || sp.isSpectator()) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;

        UUID uuid = sp.getUUID();
        if (FINALIZING_DEATH.contains(uuid)) return;

        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        if (data.getPhase() == CampaignPhase.STAGING) {
            event.setCanceled(true);
            sp.setHealth(sp.getMaxHealth());
            SiteAnchor hq = data.getHqAnchor();
            if (hq != null) {
                sp.teleportTo(server.overworld(), hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, sp.getYRot(), sp.getXRot());
                sp.fallDistance = 0.0f;
            }
            return;
        }

        if (event.getSource().is(DamageTypeTags.BYPASSES_INVULNERABILITY)) {
            PhysicalCargoCarryService.dropCarriedCrateSafe(sp, "死亡原地安全卸下貨箱");
            if (data.getDownedLogic().clearDowned(uuid) != null) {
                data.setDirty();
                syncAllClients(server, data);
            }
            cleanupRevivedPlayerAttributes(sp);
            return;
        }

        PhysicalCargoCarryService.dropCarriedCrateSafe(sp, "重傷倒地原地安全卸下貨箱");
        event.setCanceled(true);
        if (sp.isPassenger()) {
            sp.stopRiding();
        }
        sp.setHealth(1.0f);
        sp.setSprinting(false);
        sp.setPose(Pose.SWIMMING);
        applyDownedSlow(sp);

        int bleedTicks = StarfallConfig.get().core().downedBleedoutSeconds() * 20;
        BlockPos bp = sp.blockPosition();
        data.getDownedLogic().enterDowned(uuid, bleedTicks, bp.getX(), bp.getY(), bp.getZ());
        data.setDirty();
        syncAllClients(server, data);

        CoreCampaignManager.broadcast(server, String.format(
                "§c[隊友倒地] §f%s 重傷倒地於 (%d, %d, %d)！請於 %d 秒內前往右鍵救援或 Shift+右鍵扛離危險區。",
                sp.getScoreboardName(), bp.getX(), bp.getY(), bp.getZ(), bleedTicks / 20
        ));
    }

    public static void onDownedDamageGuard(LivingDamageEvent.Pre event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        if (FINALIZING_DEATH.contains(sp.getUUID())) return;
        if (event.getSource().is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        if (isPlayerDowned(server, sp.getUUID())) {
            event.setNewDamage(0.0f);
        }
    }

    public static void onDownedAttackBlock(AttackEntityEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (isPlayerDowned(sp.getServer(), sp.getUUID())) {
            event.setCanceled(true);
        }
    }

    public static void onDownedBlockBreak(BlockEvent.BreakEvent event) {
        if (!(event.getPlayer() instanceof ServerPlayer sp)) return;
        if (isPlayerDowned(sp.getServer(), sp.getUUID())) {
            event.setCanceled(true);
        }
    }

    public static void onDownedBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (isPlayerDowned(sp.getServer(), sp.getUUID())) {
            event.setCanceled(true);
        }
    }

    public static void onDownedLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (isPlayerDowned(sp.getServer(), sp.getUUID())) {
            event.setCanceled(true);
        }
    }

    public static boolean didJustSelfReviveThisTick(ServerPlayer sp) {
        if (sp == null || sp.getServer() == null) return false;
        Integer tick = LAST_SELF_REVIVE_TICK.get(sp.getUUID());
        return tick != null && sp.getServer().getTickCount() - tick <= 1;
    }

    private static boolean didJustInteractTeammateThisTick(MinecraftServer server, UUID actorUuid) {
        Integer tick = LAST_TEAMMATE_INTERACT_TICK.get(actorUuid);
        return tick != null && server.getTickCount() - tick <= 1;
    }

    public static void onDownedRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (event.getEntity() == null) return;
        if (event.getLevel().isClientSide()) {
            Player actor = event.getEntity();
            if (com.starfall.bastion.client.StarfallDownedClientState.isDowned(actor.getUUID())
                    && !event.getItemStack().is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                boolean hasOffhandInjector = event.getHand() == InteractionHand.MAIN_HAND
                        && actor.getOffhandItem().is(StarfallRegistry.SELF_REVIVE_INJECTOR.get());
                event.setCancellationResult(hasOffhandInjector ? InteractionResult.PASS : InteractionResult.FAIL);
                event.setCanceled(true);
            }
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());

        if (data.getDownedLogic().isDowned(sp.getUUID())) {
            if (!event.getItemStack().is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                boolean hasOffhandInjector = event.getHand() == InteractionHand.MAIN_HAND
                        && sp.getOffhandItem().is(StarfallRegistry.SELF_REVIVE_INJECTOR.get());
                event.setCancellationResult(hasOffhandInjector ? InteractionResult.PASS : InteractionResult.FAIL);
                event.setCanceled(true);
            }
            return;
        }

        // Suppress trailing same-click RightClickItem if rescuer just interacted with a downed teammate or self-revived
        if (didJustInteractTeammateThisTick(server, sp.getUUID())) {
            event.setCancellationResult(InteractionResult.CONSUME);
            event.setCanceled(true);
            return;
        }
        if (didJustSelfReviveThisTick(sp)
                && (event.getItemStack().isEmpty() || event.getItemStack().is(StarfallRegistry.SELF_REVIVE_INJECTOR.get()))) {
            event.setCancellationResult(InteractionResult.CONSUME);
            event.setCanceled(true);
            return;
        }

        // Shift + right-click item while carrying drops the wounded teammate cleanly
        if (sp.isShiftKeyDown() && event.getHand() == InteractionHand.MAIN_HAND) {
            UUID dropped = data.getDownedLogic().dropCarriedBy(sp.getUUID());
            if (dropped != null) {
                data.setDirty();
                sp.sendSystemMessage(Component.literal("§e[救援] §f已將傷員安全放下。"));
            }
        }
    }

    public static void onRightClickBlockHandler(PlayerInteractEvent.RightClickBlock event) {
        if (event.getEntity() == null) return;
        if (event.getLevel().isClientSide()) {
            Player actor = event.getEntity();
            if (com.starfall.bastion.client.StarfallDownedClientState.isDowned(actor.getUUID())) {
                ItemStack heldThisHand = actor.getItemInHand(event.getHand());
                if (heldThisHand.is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                    // Prevent client-side block UI/chest prediction while letting ServerboundUseItemOnPacket reach server
                    event.setUseBlock(TriState.FALSE);
                } else {
                    boolean hasOffhandInjector = event.getHand() == InteractionHand.MAIN_HAND
                            && actor.getOffhandItem().is(StarfallRegistry.SELF_REVIVE_INJECTOR.get());
                    event.setCancellationResult(hasOffhandInjector ? InteractionResult.PASS : InteractionResult.FAIL);
                    event.setCanceled(true);
                }
            }
            return;
        }
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());

        if (data.getDownedLogic().isDowned(sp.getUUID())) {
            event.setCancellationResult(InteractionResult.FAIL);
            event.setCanceled(true);
            ItemStack held = sp.getItemInHand(event.getHand());
            if (held.is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                tryUseSelfReviveInjector(sp, held);
            }
            return;
        }

        if (event.getHand() == InteractionHand.MAIN_HAND && sp.isShiftKeyDown()
                && !didJustInteractTeammateThisTick(server, sp.getUUID())) {
            if (data.getDownedLogic().dropCarriedBy(sp.getUUID()) != null) {
                data.setDirty();
                sp.sendSystemMessage(Component.literal("§e[救援] §f已將傷員安全放下。"));
            }
        }
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (event.getLevel().isClientSide()) {
            Player actor = event.getEntity();
            if (actor == null) return;
            boolean actorDowned = com.starfall.bastion.client.StarfallDownedClientState.isDowned(actor.getUUID());
            if (actorDowned) {
                // MultiPlayerGameMode.interact already sent ServerboundInteractPacket(INTERACT); consume client-side when holding injector
                // so Minecraft.startUseItem stops cleanly instead of firing a trailing RightClickItem.
                if (actor.getItemInHand(event.getHand()).is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                    event.setCancellationResult(InteractionResult.CONSUME);
                    event.setCanceled(true);
                } else {
                    event.setCancellationResult(InteractionResult.FAIL);
                    event.setCanceled(true);
                }
                return;
            }
            if (event.getHand() == InteractionHand.MAIN_HAND
                    && event.getTarget() instanceof Player target
                    && !actor.getUUID().equals(target.getUUID())
                    && com.starfall.bastion.client.StarfallDownedClientState.isDowned(target.getUUID())) {
                // MultiPlayerGameMode.interact already queued ServerboundInteractPacket; consume on client so held item use()/RightClickItem does NOT fire.
                event.setCancellationResult(InteractionResult.CONSUME);
                event.setCanceled(true);
            }
            return;
        }
        handleTeammateInteract(event.getEntity(), event.getTarget(), event.getHand(), () -> {
            event.setCancellationResult(InteractionResult.CONSUME);
            event.setCanceled(true);
        });
    }

    /**
     * Clients send BOTH EntityInteractSpecific (INTERACT_AT) and EntityInteract (INTERACT) on a single entity right-click.
     * Only block EntityInteractSpecific when the actor is downed (preventing mounting/interaction); let EntityInteract
     * drive teammate revive/carry cleanly once per click.
     */
    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        if (event.getEntity() == null) return;
        if (event.getLevel().isClientSide()) {
            if (com.starfall.bastion.client.StarfallDownedClientState.isDowned(event.getEntity().getUUID())) {
                event.setCancellationResult(InteractionResult.FAIL);
                event.setCanceled(true);
            }
            return;
        }
        if (event.getEntity() instanceof ServerPlayer sp && isPlayerDowned(sp.getServer(), sp.getUUID())) {
            event.setCancellationResult(InteractionResult.FAIL);
            event.setCanceled(true);
        }
    }

    private static void handleTeammateInteract(
            Player rawActor,
            net.minecraft.world.entity.Entity rawTarget,
            InteractionHand hand,
            Runnable cancelFn
    ) {
        if (!(rawActor instanceof ServerPlayer rescuer) || rescuer.level().isClientSide()) return;
        MinecraftServer server = rescuer.getServer();
        if (server == null) return;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        DownedLogic logic = data.getDownedLogic();

        // Block ALL entity interactions (vehicles, boats, mounts, NPCs) while downed; allow self-revive injector in hand
        if (logic.isDowned(rescuer.getUUID())) {
            cancelFn.run();
            ItemStack held = rescuer.getItemInHand(hand);
            if (held.is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                tryUseSelfReviveInjector(rescuer, held);
            }
            return;
        }
        if (hand != InteractionHand.MAIN_HAND) return;
        if (!(rawTarget instanceof ServerPlayer wounded)) return;
        if (rescuer.getUUID().equals(wounded.getUUID())) return;
        if (!logic.isDowned(wounded.getUUID())) return;

        LAST_TEAMMATE_INTERACT_TICK.put(rescuer.getUUID(), server.getTickCount());
        cancelFn.run();
        if (rescuer.isShiftKeyDown()) {
            boolean wasCarrying = wounded.getUUID().equals(logic.getCarriedWounded(rescuer.getUUID()));
            if (logic.toggleCarry(rescuer.getUUID(), wounded.getUUID())) {
                data.setDirty();
                rescuer.sendSystemMessage(Component.literal(wasCarrying ? "§e[救援] §f已放下傷員。" : "§b[救援] §f已扛起傷員 " + wounded.getScoreboardName() + "，Shift+右鍵放下。"));
            }
            return;
        }

        // 0-cost teammate revive (5 steps / 5s, boosted by Medic class rig)
        float revMult = com.starfall.bastion.companion.ClassLoadoutAndRefillService.getReviveSpeedMultiplier(rescuer);
        float step = (1.0f / Math.max(1.0f, (float) StarfallConfig.get().core().reviveDurationSeconds())) * revMult;
        boolean done = advanceReviveStep(server, data, wounded, step, 6.0f);
        if (done) {
            rescuer.sendSystemMessage(Component.literal("§a[救援成功] §f已拉起隊友 " + wounded.getScoreboardName() + "！"));
        } else {
            DownedLogic.DownedRecord rec = logic.getRecord(wounded.getUUID());
            int pct = rec == null ? 100 : Math.round(rec.reviveProgress * 100.0f);
            rescuer.displayClientMessage(Component.literal("§a[救援中] §f" + wounded.getScoreboardName() + " " + pct + "%"), true);
        }
    }

    /**
     * Public Phase 5 AI Medic hook: advances downed revive progress at zero credit cost.
     */
    public static boolean aiMedicReviveStep(ServerPlayer downed, float step) {
        return aiMedicReviveStep(downed, step, 6.0f);
    }

    public static boolean aiMedicReviveStep(ServerPlayer downed, float step, float targetHp) {
        if (downed == null || downed.level().isClientSide()) return false;
        MinecraftServer server = downed.getServer();
        if (server == null) return false;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        return advanceReviveStep(server, data, downed, step, targetHp);
    }

    private static boolean advanceReviveStep(
            MinecraftServer server,
            CampaignSavedData data,
            ServerPlayer wounded,
            float step,
            float targetHp
    ) {
        boolean revived = data.getDownedLogic().advanceRevive(wounded.getUUID(), step);
        data.setDirty();
        if (revived) {
            completeRevive(server, data, wounded, targetHp);
            return true;
        }
        return false;
    }

    public static boolean tryUseSelfReviveInjector(ServerPlayer sp, ItemStack stack) {
        MinecraftServer server = sp.getServer();
        if (server == null) return false;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        DownedLogic logic = data.getDownedLogic();
        if (!logic.isDowned(sp.getUUID())) {
            sp.sendSystemMessage(Component.literal("§7[醫療] §f僅在倒地重傷狀態下可使用緊急自救針。"));
            return false;
        }
        long now = sp.level().getGameTime();
        long cdTicks = StarfallConfig.get().core().selfReviveCooldownSeconds() * 20L;
        if (!logic.trySelfRevive(sp.getUUID(), now, cdTicks)) {
            long remSec = Math.max(1L, logic.remainingSelfReviveCooldownTicks(sp.getUUID(), now) / 20L);
            sp.sendSystemMessage(Component.literal("§c[自救冷卻中] §f緊急自救注射針仍需冷卻 " + remSec + " 秒！"));
            return false;
        }
        if (!sp.isCreative()) {
            stack.shrink(1);
        }
        LAST_SELF_REVIVE_TICK.put(sp.getUUID(), server.getTickCount());
        data.setDirty();
        completeRevive(server, data, sp, StarfallConfig.get().core().selfReviveHealHp());
        sp.sendSystemMessage(Component.literal("§a[緊急自救] §f已注入腎上腺素並脫離倒地狀態！"));
        return true;
    }

    private static void completeRevive(
            MinecraftServer server,
            CampaignSavedData data,
            ServerPlayer player,
            float targetHp
    ) {
        player.setHealth(Math.max(1.0f, Math.min(player.getMaxHealth(), targetHp)));
        cleanupRevivedPlayerAttributes(player);
        syncAllClients(server, data);
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        activeServer = server;
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        DownedLogic logic = data.getDownedLogic();

        List<DownedLogic.DownedRecord> records = logic.listDowned();
        if (records.isEmpty()) {
            partyWipeGraceTicks = 0;
            return;
        }

        List<ServerPlayer> expired = new ArrayList<>();
        for (DownedLogic.DownedRecord rec : records) {
            ServerPlayer sp = server.getPlayerList().getPlayer(rec.playerUuid);
            if (sp == null) continue;

            if (sp.isPassenger()) {
                sp.stopRiding();
            }
            if (sp.getPose() != Pose.SWIMMING) {
                sp.setPose(Pose.SWIMMING);
            }
            if (sp.isSprinting()) {
                sp.setSprinting(false);
            }
            applyDownedSlow(sp);

            if (rec.carrierUuid != null) {
                ServerPlayer carrier = server.getPlayerList().getPlayer(rec.carrierUuid);
                if (carrier == null || !carrier.isAlive() || logic.isDowned(carrier.getUUID())) {
                    logic.dropCarriedBy(rec.carrierUuid);
                    data.setDirty();
                } else {
                    if (sp.level() != carrier.level() && carrier.level() instanceof ServerLevel targetLevel) {
                        sp.teleportTo(targetLevel, carrier.getX(), carrier.getY() + 0.85, carrier.getZ(), sp.getYRot(), sp.getXRot());
                    } else {
                        sp.teleportTo(carrier.getX(), carrier.getY() + 0.85, carrier.getZ());
                    }
                    sp.fallDistance = 0.0f;
                }
            }

            DownedLogic.TickOutcome outcome = logic.tickDowned(rec.playerUuid);
            if (outcome == DownedLogic.TickOutcome.BLEEDOUT_EXPIRED) {
                expired.add(sp);
            }
        }
        data.setDirty();

        for (ServerPlayer sp : expired) {
            finalizeBleedoutOrGiveup(server, sp, "失血過多");
        }

        // Multiplayer party-wipe check: >= 2 non-spectator players online, ALL downed, none with usable injector
        evaluatePartyWipeRoster(server, overworld, logic, server.getPlayerList().getPlayers());
    }

    /**
     * Evaluates multiplayer party-wipe condition across a roster (also callable by probes).
     * Returns true if party-wipe executed.
     */
    public static boolean evaluatePartyWipeRoster(
            MinecraftServer server,
            ServerLevel overworld,
            DownedLogic logic,
            List<? extends ServerPlayer> roster
    ) {
        List<ServerPlayer> activeRoster = new ArrayList<>();
        boolean anyHealthy = false;
        boolean anyUsableInjector = false;
        long nowTick = overworld.getGameTime();
        for (ServerPlayer sp : roster) {
            if (sp == null || sp.isSpectator()) continue;
            activeRoster.add(sp);
            if (!logic.isDowned(sp.getUUID())) {
                anyHealthy = true;
                break;
            }
            if (logic.remainingSelfReviveCooldownTicks(sp.getUUID(), nowTick) == 0L
                    && hasSelfReviveInjector(sp)) {
                anyUsableInjector = true;
            }
        }
        if (activeRoster.size() >= 2 && !anyHealthy && !anyUsableInjector) {
            partyWipeGraceTicks++;
            if (partyWipeGraceTicks >= 60) {
                partyWipeGraceTicks = 0;
                for (ServerPlayer sp : activeRoster) {
                    if (logic.isDowned(sp.getUUID())) {
                        finalizeBleedoutOrGiveup(server, sp, "全隊團滅");
                    }
                }
                return true;
            }
        } else {
            partyWipeGraceTicks = 0;
        }
        return false;
    }

    private static boolean hasSelfReviveInjector(ServerPlayer sp) {
        Inventory inv = sp.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (inv.getItem(i).is(StarfallRegistry.SELF_REVIVE_INJECTOR.get())) {
                return true;
            }
        }
        return false;
    }

    public static boolean giveUp(ServerPlayer sp) {
        MinecraftServer server = sp.getServer();
        if (server == null) return false;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        if (!data.getDownedLogic().isDowned(sp.getUUID())) {
            return false;
        }
        finalizeBleedoutOrGiveup(server, sp, "戰地放棄");
        return true;
    }

    public static boolean dropCarriedTeammate(ServerPlayer carrier) {
        if (carrier == null || carrier.getServer() == null) return false;
        CampaignSavedData data = CampaignSavedData.get(carrier.getServer().overworld());
        if (data.getDownedLogic().dropCarriedBy(carrier.getUUID()) != null) {
            data.setDirty();
            return true;
        }
        return false;
    }

    public static void finalizeBleedoutOrGiveup(MinecraftServer server, ServerPlayer sp, String reason) {
        UUID uuid = sp.getUUID();
        if (!FINALIZING_DEATH.add(uuid)) return;
        try {
            ServerLevel overworld = server.overworld();
            ServerLevel deathLevel = sp.level() instanceof ServerLevel sl ? sl : overworld;
            CampaignSavedData data = CampaignSavedData.get(overworld);
            data.getDownedLogic().clearDowned(uuid);

            // Capture entire inventory (main + armor + offhand) into Foxhole Relic Crate
            List<ItemStack> captured = new ArrayList<>();
            Inventory inv = sp.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack st = inv.getItem(i);
                if (!st.isEmpty()) {
                    captured.add(st.copy());
                }
            }
            inv.clearContent();
            sp.inventoryMenu.broadcastChanges();

            BlockPos cratePos = null;
            if (!captured.isEmpty()) {
                cratePos = findSafeCratePos(deathLevel, sp.blockPosition(), data);
                deathLevel.setBlock(cratePos, StarfallRegistry.FOXHOLE_RELIC_CRATE.get().defaultBlockState(), 3);
                UUID crateId = UUID.randomUUID();
                BlockEntity be = deathLevel.getBlockEntity(cratePos);
                if (be instanceof StarfallRegistry.FoxholeRelicCrateBlockEntity crateBe) {
                    crateBe.populate(crateId, uuid, sp.getScoreboardName(), data.getDayNumber(), captured);
                }

                String dimId = deathLevel.dimension().location().toString();
                data.putRelicCrate(new CampaignSavedData.RelicCrateRecord(
                        crateId,
                        uuid,
                        sp.getScoreboardName(),
                        dimId,
                        cratePos.getX(),
                        cratePos.getY(),
                        cratePos.getZ(),
                        deathLevel.getGameTime(),
                        data.getDayNumber()
                ));
            }

            // Respawn player at Bastion Core with ZERO day rollback
            sp.setHealth(sp.getMaxHealth());
            sp.getFoodData().setFoodLevel(20);
            sp.getFoodData().setSaturation(5.0f);
            sp.removeAllEffects();
            cleanupRevivedPlayerAttributes(sp);

            SiteAnchor hq = data.getHqAnchor();
            if (hq != null) {
                sp.teleportTo(overworld, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, sp.getYRot(), sp.getXRot());
            } else {
                BlockPos spawn = overworld.getSharedSpawnPos();
                sp.teleportTo(overworld, spawn.getX() + 0.5, spawn.getY() + 1.0, spawn.getZ() + 0.5, sp.getYRot(), sp.getXRot());
            }
            sp.fallDistance = 0.0f;
            data.setDirty();
            syncAllClients(server, data);

            if (cratePos != null) {
                CoreCampaignManager.broadcast(server, String.format(
                        "§e[散兵坑遺物箱] §f%s (%s) 已於核心重生（天數不回溯）！已封存 %d 格裝備於遺物箱 (%d, %d, %d)。",
                        sp.getScoreboardName(), reason, captured.size(),
                        cratePos.getX(), cratePos.getY(), cratePos.getZ()
                ));
            } else {
                CoreCampaignManager.broadcast(server, String.format(
                        "§e[重傷陣亡] §f%s (%s) 已於核心重生（天數不回溯；無攜帶物資，未生成空遺物箱）。",
                        sp.getScoreboardName(), reason
                ));
            }
        } finally {
            FINALIZING_DEATH.remove(uuid);
        }
    }

    public static void interactRelicCrate(ServerLevel level, BlockPos pos, ServerPlayer player) {
        MinecraftServer server = level.getServer();
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof StarfallRegistry.FoxholeRelicCrateBlockEntity crateBe)) {
            return;
        }
        List<ItemStack> leftover = crateBe.drainToPlayer(player);
        player.inventoryMenu.broadcastChanges();
        if (crateBe.isEmpty()) {
            data.removeRelicCrate(crateBe.getCrateId());
            String dimId = level.dimension().location().toString();
            CampaignSavedData.RelicCrateRecord byPos = data.findRelicCrateAt(dimId, pos.getX(), pos.getY(), pos.getZ());
            if (byPos != null) {
                data.removeRelicCrate(byPos.crateId());
            }
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 3);
            player.sendSystemMessage(Component.literal("§a[遺物箱回收] §f已取回全數戰地物資，散兵坑遺物箱已自動移除。"));
        } else {
            player.sendSystemMessage(Component.literal(
                    "§e[遺物箱] §f背包空間不足，尚餘 " + leftover.size() + " 格物資安全留存於遺物箱內。"
            ));
        }
    }

    public static void clearAllDownedOnCoreRollback(MinecraftServer server) {
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        data.getDownedLogic().clearAllDownedOnly();
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            cleanupRevivedPlayerAttributes(sp);
        }
        syncAllClients(server, data);
    }

    private static BlockPos findSafeCratePos(ServerLevel level, BlockPos origin, CampaignSavedData data) {
        int minY = level.getMinBuildHeight() + 1;
        int maxY = level.getMaxBuildHeight() - 2;
        SiteAnchor hq = data.getHqAnchor();
        boolean isOverworld = level.dimension().location().toString().equals("minecraft:overworld");
        for (int dy = 0; dy <= 24; dy++) {
            for (int r = 0; r <= 4; r++) {
                for (int dx = -r; dx <= r; dx++) {
                    for (int dz = -r; dz <= r; dz++) {
                        int y = Math.max(minY, Math.min(maxY, origin.getY() + dy));
                        BlockPos cand = new BlockPos(origin.getX() + dx, y, origin.getZ() + dz);
                        if (isOverworld && hq != null && cand.getX() == hq.x() && cand.getY() == hq.y() && cand.getZ() == hq.z()) {
                            continue;
                        }
                        BlockState cur = level.getBlockState(cand);
                        if (!cur.is(StarfallRegistry.BASTION_CORE.get())
                                && !cur.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())
                                && !cur.is(Blocks.BEDROCK)
                                && (cur.isAir() || cur.canBeReplaced())) {
                            return cand;
                        }
                    }
                }
            }
        }
        // Fallback: pick highest non-protected block above origin up to maxY
        for (int y = Math.min(maxY, origin.getY() + 1); y <= maxY; y++) {
            BlockPos cand = new BlockPos(origin.getX(), y, origin.getZ());
            BlockState cur = level.getBlockState(cand);
            if (!cur.is(StarfallRegistry.BASTION_CORE.get())
                    && !cur.is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())
                    && !cur.is(Blocks.BEDROCK)) {
                return cand;
            }
        }
        return new BlockPos(origin.getX(), maxY, origin.getZ());
    }

    private static void applyDownedSlow(ServerPlayer player) {
        AttributeInstance attr = player.getAttribute(Attributes.MOVEMENT_SPEED);
        if (attr != null && !attr.hasModifier(DOWNED_SLOW_ID)) {
            attr.addTransientModifier(new AttributeModifier(
                    DOWNED_SLOW_ID, -0.75, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL
            ));
        }
    }

    private static void cleanupRevivedPlayerAttributes(ServerPlayer player) {
        if (player.getPose() == Pose.SWIMMING) {
            player.setPose(Pose.STANDING);
        }
        AttributeInstance attr = player.getAttribute(Attributes.MOVEMENT_SPEED);
        if (attr != null && attr.hasModifier(DOWNED_SLOW_ID)) {
            attr.removeModifier(DOWNED_SLOW_ID);
        }
    }

    private static void syncAllClients(MinecraftServer server, CampaignSavedData data) {
        List<UUID> uuids = new ArrayList<>();
        for (DownedLogic.DownedRecord r : data.getDownedLogic().listDowned()) {
            uuids.add(r.playerUuid);
        }
        PacketDistributor.sendToAllPlayers(SyncDownedStatePayload.fromUuids(uuids));
    }
}
