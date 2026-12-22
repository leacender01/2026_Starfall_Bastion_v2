package com.starfall.bastion.core;

import com.starfall.bastion.building.BuildingConfig;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.SlicedBuildScheduler;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.building.TerrainGrid;
import com.starfall.bastion.building.TerrainSiteScanner;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.RepairHammerService;
import com.starfall.bastion.construction.SapperToolService;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.DawnSnapshot;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Core campaign lifecycle manager:
 * - STAGING site selection & confirmation
 * - READY -> ACTIVE start, daytime non-combat PAUSE/RESUME (zero radius/adventure lock)
 * - Daily 06:00 DawnSnapshot ring buffer (3 days) & core_zero instant in-place rollback
 * - Minimalist ActionBar HUD
 */
public final class CoreCampaignManager {
    @FunctionalInterface
    public interface DawnRestoreHook {
        void onDawnRestore(MinecraftServer server, DawnSnapshot snapshot);
    }

    public record ActionResult(boolean ok, String message) {}

    private static final List<DawnRestoreHook> DAWN_RESTORE_HOOKS = new ArrayList<>();
    private static int hudTickCounter = 0;

    private CoreCampaignManager() {}

    public static void registerDawnRestoreHook(DawnRestoreHook hook) {
        if (hook != null && !DAWN_RESTORE_HOOKS.contains(hook)) {
            DAWN_RESTORE_HOOKS.add(hook);
        }
    }

    public static void onServerStarted(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        overworld.getGameRules().getRule(GameRules.RULE_NATURAL_REGENERATION).set(false, server);
        if (data.getPhase() == CampaignPhase.STAGING) {
            overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
            overworld.setDayTime(6000L);
            if (data.getHqAnchor() == null || data.getCitadelAnchor() == null) {
                planCandidateSite(overworld, data, data.getTerrainMode());
            }
        } else if (data.getPhase() == CampaignPhase.READY || data.getPhase() == CampaignPhase.PAUSED) {
            overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
            if (data.getHqAnchor() != null) {
                overworld.setChunkForced(data.getHqAnchor().x() >> 4, data.getHqAnchor().z() >> 4, true);
            }
        } else if (data.getPhase() == CampaignPhase.ACTIVE) {
            overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(true, server);
            if (data.getHqAnchor() != null) {
                overworld.setChunkForced(data.getHqAnchor().x() >> 4, data.getHqAnchor().z() >> 4, true);
            }
        }
    }

    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        long startCredits = StarfallConfig.get().core().startingCredits();
        if (data.getLedger().ensurePlayerInitialized(sp.getUUID(), startCredits)) {
            data.setDirty();
        }
        CampaignSavedData.PendingRollback pending = data.consumePendingRollback(sp.getUUID());
        if (pending != null) {
            restoreSinglePlayerFromBytes(server, data, sp, pending.nbtBytes());
            Map<UUID, Long> wallets = new LinkedHashMap<>(data.getLedger().snapshotPlayerCredits());
            wallets.put(sp.getUUID(), pending.credits());
            data.getLedger().restoreExact(wallets, data.getLedger().getTeamTreasuryCredits(), data.getLedger().getTeamTechCores());
            data.setDirty();
            sp.sendSystemMessage(Component.literal("§b[星殞系統] §f已套用核心歸零黎明回溯至 Day " + pending.dayNumber() + "。"));
        }
        if (data.getPhase() == CampaignPhase.STAGING) {
            sp.sendSystemMessage(Component.literal(
                    "§b[星殞選址] §f目前處於安全待機。指令：§e/starfall site reroll [plains|mountain|sea]§f、"
                            + "§e/starfall site difficulty <relaxed|standard|nightmare|apocalypse>§f、"
                            + "§a/starfall site confirm"
            ));
        } else {
            grantStarterEngineerKit(sp, data, false);
            if (data.getPhase() == CampaignPhase.ACTIVE || data.getPhase() == CampaignPhase.PAUSED) {
                DawnSnapshot latest = data.getDawnSnapshots().latest();
                if (latest != null && latest.copyPlayerNbt(sp.getUUID()) == null) {
                    byte[] joinNbt = encodePlayerSnapshot(sp);
                    data.getDawnSnapshots().push(latest.withPlayerSnapshot(
                            sp.getUUID(), data.getLedger().getCredits(sp.getUUID()), joinNbt
                    ));
                    data.setDirty();
                }
            }
        }
        RepairHammerService.syncHammerStateToPlayer(overworld, data, sp);
        SapperToolService.syncShovelStateToPlayer(data, sp);
    }

    public static void onStagingDamageGuard(LivingDamageEvent.Pre event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (sp.level().isClientSide()) return;
        if (event.getSource().is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return;
        MinecraftServer server = sp.getServer();
        if (server == null) return;
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        if (data.getPhase() == CampaignPhase.STAGING) {
            event.setNewDamage(0.0f);
        }
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);

        // Global hunger removal & hardcore medical-only healing lock
        if (hudTickCounter % 10 == 0) {
            for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                if (sp.getFoodData().getFoodLevel() != 20) {
                    sp.getFoodData().setFoodLevel(20);
                }
                if (sp.getFoodData().getSaturationLevel() != 0.0f) {
                    sp.getFoodData().setSaturation(0.0f);
                }
                sp.getFoodData().setExhaustion(0.0f);
            }
        }
        if (data.getPhase() == CampaignPhase.STAGING) {
            // keep daylight frozen during staging
        } else if (data.getPhase() == CampaignPhase.READY) {
            overworld.setDayTime(0L);
        } else if (data.getPhase() == CampaignPhase.PAUSED) {
            overworld.setDayTime(data.getPausedDayTime());
        } else if (data.getPhase() == CampaignPhase.ACTIVE) {
            long dayTime = overworld.getDayTime();
            int currentDay = Math.max(1, (int) (dayTime / 24000L) + 1);
            if (currentDay > data.getDayNumber()) {
                data.setDayNumber(currentDay);
                captureDawnSnapshot(server, data, currentDay, (currentDay - 1L) * 24000L);
                broadcast(server, "§e[黎明快照] §f已進入 Day " + currentDay + " (06:00)，已自動封存基地黎明狀態。");
            }
        }

        hudTickCounter++;
        if (hudTickCounter >= 20) {
            hudTickCounter = 0;
            if (overworld.getGameRules().getBoolean(GameRules.RULE_NATURAL_REGENERATION)) {
                overworld.getGameRules().getRule(GameRules.RULE_NATURAL_REGENERATION).set(false, server);
            }
            pushTextHud(server, data);
        }
    }

    public static ActionResult rerollSite(MinecraftServer server, TerrainMode requestedMode) {
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        if (data.getPhase() != CampaignPhase.STAGING) {
            return new ActionResult(false, "僅限選址待機階段 (STAGING) 可重骰基地位置。");
        }
        TerrainMode mode = requestedMode != null ? requestedMode : data.getTerrainMode();
        data.setTerrainMode(mode);
        data.incrementRerollNonce();
        planCandidateSite(overworld, data, mode);
        SiteAnchor hq = data.getHqAnchor();
        CitadelAnchor cit = data.getCitadelAnchor();
        double dist = SitePlanner.horizontalDistance(hq.x(), hq.z(), cit);
        return new ActionResult(true, String.format(
                "已重新規劃選址 [%s]：主基地 (%d, %d, %d)，敵方主堡 (%d, %d) 距離 %.0fm",
                mode.zhLabel(), hq.x(), hq.y(), hq.z(), cit.x(), cit.z(), dist
        ));
    }

    public static ActionResult setDifficulty(MinecraftServer server, DifficultyId difficulty) {
        if (difficulty == null) {
            return new ActionResult(false, "未知難度，請選擇 relaxed / standard / nightmare / apocalypse。");
        }
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        if (data.getPhase() != CampaignPhase.STAGING && data.getPhase() != CampaignPhase.READY) {
            return new ActionResult(false, "戰役啟動後無法變更難度。");
        }
        data.setDifficulty(difficulty);
        return new ActionResult(true, "已設定戰役難度：" + difficulty.zhLabel() + " (" + difficulty.id() + ")");
    }

    public static ActionResult confirmSite(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        if (data.getPhase() != CampaignPhase.STAGING) {
            return new ActionResult(false, "已完成定址，目前階段為：" + data.getPhase().zhLabel());
        }
        if (data.getHqAnchor() == null || data.getCitadelAnchor() == null) {
            planCandidateSite(overworld, data, data.getTerrainMode());
        }
        SiteAnchor hq = data.getHqAnchor();
        CitadelAnchor cit = data.getCitadelAnchor();

        // Re-sample true terrain surface right before placement so y is exact
        int exactY = sampleSurfaceY(overworld, hq.x(), hq.z(), data.getTerrainMode());
        hq = new SiteAnchor(hq.x(), exactY, hq.z());
        data.setHqAnchor(hq);

        buildCoreLandingPlatform(overworld, hq);
        overworld.setChunkForced(hq.x() >> 4, hq.z() >> 4, true);

        BlockPos spawnPos = new BlockPos(hq.x(), hq.y() + 1, hq.z());
        overworld.setDefaultSpawnPos(spawnPos, 0.0f);
        overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
        overworld.getGameRules().getRule(GameRules.RULE_NATURAL_REGENERATION).set(false, server);
        overworld.setDayTime(0L);
        int maxHp = StarfallConfig.get().core().coreMaxHp();
        data.setCoreHp(maxHp, maxHp);
        data.setDayNumber(0);
        data.setPhase(CampaignPhase.READY);

        long startCredits = StarfallConfig.get().core().startingCredits();
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            data.getLedger().ensurePlayerInitialized(sp.getUUID(), startCredits);
            sp.teleportTo(overworld, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, sp.getYRot(), sp.getXRot());
            sp.fallDistance = 0.0f;
            grantStarterEngineerKit(sp, data, false);
        }
        data.setDirty();
        BuildingEngineManager.beginInitialCampaignBuild(server, data);

        double dist = SitePlanner.horizontalDistance(hq.x(), hq.z(), cit);
        String msg = String.format(
                "§a[基地定址完成] §f模式：%s | 難度：%s | 核心座標：(%d, %d, %d) | 敵主堡距離：%.0fm。"
                        + "正在以 <3ms/tick 無感分幀施工基地與戰備公路，完工後右鍵核心或輸入 §e/starfall core start §f啟動 Day 1！",
                data.getTerrainMode().zhLabel(), data.getDifficulty().zhLabel(),
                hq.x(), hq.y(), hq.z(), dist
        );
        broadcast(server, msg);
        return new ActionResult(true, msg);
    }

    public static int grantStarterEngineerKit(ServerPlayer sp, CampaignSavedData data, boolean toolsOnly) {
        if (sp == null || data == null) return 0;
        int given = 0;
        given += ensureAtLeastItem(sp, com.starfall.bastion.registry.StarfallRegistry.REPAIR_HAMMER.get(), 1);
        given += ensureAtLeastItem(sp, com.starfall.bastion.registry.StarfallRegistry.SAPPER_SHOVEL.get(), 1);
        given += ensureAtLeastItem(sp, com.starfall.bastion.registry.StarfallRegistry.SAPPER_AXE.get(), 1);
        if (!toolsOnly && data.markStarterKitGranted(sp.getUUID())) {
            giveStackSafe(sp, new net.minecraft.world.item.ItemStack(com.starfall.bastion.registry.StarfallRegistry.FOXHOLE_CRATE.get(), 1));
            giveStackSafe(sp, new net.minecraft.world.item.ItemStack(com.starfall.bastion.registry.StarfallRegistry.BUNKER_CRATE.get(), 1));
            giveStackSafe(sp, new net.minecraft.world.item.ItemStack(com.starfall.bastion.registry.StarfallRegistry.MG_EMPLACEMENT.get(), 1));
            giveStackSafe(sp, new net.minecraft.world.item.ItemStack(com.starfall.bastion.registry.StarfallRegistry.FIELD_ARTILLERY.get(), 1));
            given += 4;
            sp.sendSystemMessage(Component.literal(
                    "§a[戰時工兵補給] §f已配發：戰術建築維修槌、工兵戰術鍬、工兵破障斧與 4 種戰地貨箱。"
                            + "（§e普通右鍵§f規劃選點、§eShift+長按右鍵§f敲建／開挖、§eShift+滾輪§f切模式、§eV§f切樣式、§eH§f切高度）"
            ));
        }
        return given;
    }

    private static int ensureAtLeastItem(ServerPlayer sp, net.minecraft.world.level.ItemLike itemLike, int targetCount) {
        var item = itemLike.asItem();
        int have = 0;
        for (int i = 0; i < sp.getInventory().getContainerSize(); i++) {
            var st = sp.getInventory().getItem(i);
            if (!st.isEmpty() && st.is(item)) have += st.getCount();
        }
        int need = targetCount - have;
        if (need <= 0) return 0;
        giveStackSafe(sp, new net.minecraft.world.item.ItemStack(item, need));
        return need;
    }

    private static void giveStackSafe(ServerPlayer sp, net.minecraft.world.item.ItemStack stack) {
        if (!sp.getInventory().add(stack) && !stack.isEmpty()) {
            sp.drop(stack, false);
        }
    }

    public static ActionResult startCampaign(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        if (data.getPhase() != CampaignPhase.READY) {
            return new ActionResult(false, "僅限核心待啟動狀態 (READY) 可啟動戰役，目前：" + data.getPhase().zhLabel());
        }
        StructureRegistry.HqCompoundState hqState = data.getStructureRegistry().getHqState();
        if (hqState == null || !hqState.hqBuildComplete()
                || BuildingEngineManager.getScheduler().hasCategory(SlicedBuildScheduler.JobCategory.HQ_BUILD)) {
            int pct = hqState == null ? 0 : hqState.progressPercent();
            return new ActionResult(false, "基地仍在分幀施工中 (" + pct + "%)，請等待施工 100% 完工後再啟動 Day 1。");
        }
        int maxHp = StarfallConfig.get().core().coreMaxHp();
        data.setCoreHp(maxHp, maxHp);
        long startTech = StarfallConfig.get().core().startingTechCores();
        if (startTech > 0L && data.getLedger().getTeamTechCores() == 0L) {
            data.getLedger().grantTechCores(startTech);
        }
        data.setDayNumber(1);
        data.setPhase(CampaignPhase.ACTIVE);
        overworld.setDayTime(0L);
        overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(true, server);
        overworld.getGameRules().getRule(GameRules.RULE_NATURAL_REGENERATION).set(false, server);

        com.starfall.bastion.warfront.WarfrontStore ws = data.getWarfrontStore();
        ws.setFriendlyWaveCooldownTicks(40);
        ws.setDaytimeSkirmishCooldownTicks(3600);
        ws.setNightSurgeCooldownTicks(1200);
        com.starfall.bastion.warfront.OutpostContestAndContractService.syncOutpostsFromRegistry(data);
        long graceUntil = overworld.getGameTime() + 3600L;
        for (com.starfall.bastion.warfront.WarfrontStore.OutpostWarState st : ws.allOutposts()) {
            if (st.owner == com.starfall.bastion.warfront.WarfrontStore.Faction.FRIENDLY) {
                st.graceUntilGameTime = Math.max(st.graceUntilGameTime, graceUntil);
            }
        }
        data.setDirty();

        captureDawnSnapshot(server, data, 1, 0L);
        String msg = "§a[戰役啟動] §fDay 1 開始！已封存 Day 1 黎明快照，注意 20-TPS 防線部署與夜間防衛。";
        broadcast(server, msg);
        return new ActionResult(true, msg);
    }

    public static ActionResult pauseCampaign(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        if (data.getPhase() != CampaignPhase.ACTIVE) {
            return new ActionResult(false, "僅限戰役進行中可暫停，目前：" + data.getPhase().zhLabel());
        }
        StarfallConfig.CoreRules cfg = StarfallConfig.get().core();
        long timeOfDay = overworld.getDayTime() % 24000L;
        if (timeOfDay >= cfg.pauseDaytimeMaxTick()) {
            return new ActionResult(false, "夜間或黃昏警戒期間禁止暫停！僅限白天非交戰期暫停。");
        }
        SiteAnchor hq = data.getHqAnchor();
        if (hq != null) {
            double r = cfg.pauseCombatRadius();
            double rSq = r * r;
            int nearbyCount = 0;
            for (Entity e : overworld.getAllEntities()) {
                if (isHostileEntity(e) && e.isAlive() && !e.isRemoved()) {
                    double dx = e.getX() - (hq.x() + 0.5);
                    double dz = e.getZ() - (hq.z() + 0.5);
                    if (dx * dx + dz * dz <= rSq) {
                        nearbyCount++;
                    }
                }
            }
            if (nearbyCount > 0) {
                return new ActionResult(false, "核心周邊 " + (int) r + "m 內仍有敵對目標 (" + nearbyCount + " 隻)，交戰期間禁止暫停！");
            }
        }
        data.setPausedDayTime(overworld.getDayTime());
        data.setPhase(CampaignPhase.PAUSED);
        overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
        String msg = "§b[核心暫停] §f時間與自然生怪已凍結（無半徑限制、無冒險模式鎖定），可自由規劃建設。";
        broadcast(server, msg);
        return new ActionResult(true, msg);
    }

    public static ActionResult resumeCampaign(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        if (data.getPhase() != CampaignPhase.PAUSED) {
            return new ActionResult(false, "目前並非暫停狀態，無法繼續。");
        }
        overworld.setDayTime(data.getPausedDayTime());
        data.setPhase(CampaignPhase.ACTIVE);
        overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(true, server);
        overworld.getGameRules().getRule(GameRules.RULE_NATURAL_REGENERATION).set(false, server);
        String msg = "§a[核心恢復] §f戰役時間恢復推進（Day " + data.getDayNumber() + "）。";
        broadcast(server, msg);
        return new ActionResult(true, msg);
    }

    public static void interactCoreBlock(ServerLevel clickedLevel, ServerPlayer player) {
        MinecraftServer server = clickedLevel.getServer();
        CampaignSavedData data = CampaignSavedData.get(server.overworld());
        ActionResult res;
        if (data.getPhase() == CampaignPhase.READY) {
            res = startCampaign(server);
        } else if (data.getPhase() == CampaignPhase.ACTIVE) {
            res = pauseCampaign(server);
        } else if (data.getPhase() == CampaignPhase.PAUSED) {
            res = resumeCampaign(server);
        } else {
            res = new ActionResult(false, "目前階段：" + data.getPhase().zhLabel());
        }
        player.sendSystemMessage(Component.literal((res.ok() ? "§a" : "§c") + res.message()));
    }

    public static ActionResult damageCore(MinecraftServer server, int amount) {
        if (amount <= 0) {
            return new ActionResult(false, "傷害量必須大於 0。");
        }
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        if (data.getPhase() != CampaignPhase.ACTIVE && data.getPhase() != CampaignPhase.PAUSED) {
            return new ActionResult(false, "戰役尚未啟動，核心不受傷害。");
        }
        int nextHp = Math.max(0, data.getCoreHp() - amount);
        data.setCoreHp(nextHp, data.getCoreMaxHp());
        if (nextHp <= 0) {
            return triggerCoreZeroRollback(server);
        }
        return new ActionResult(true, "堡壘核心受損 -" + amount + " HP（剩餘 " + nextHp + " / " + data.getCoreMaxHp() + "）。");
    }

    public static ActionResult triggerCoreZeroRollback(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        CampaignSavedData data = CampaignSavedData.get(overworld);
        DawnSnapshot snap = data.getDawnSnapshots().latest();
        if (snap == null) {
            int maxHp = data.getCoreMaxHp();
            data.setCoreHp(maxHp, maxHp);
            return new ActionResult(false, "找不到黎明快照，已緊急修復核心 HP。");
        }

        // Clear downed states & hostile entities (Monster + Phantom/Ghast/Slime) in loaded Overworld chunks
        DownedAndRelicManager.clearAllDownedOnCoreRollback(server);
        List<Entity> toDiscard = new ArrayList<>();
        for (Entity e : overworld.getAllEntities()) {
            if (isHostileEntity(e) && e.isAlive()) {
                toDiscard.add(e);
            }
        }
        for (Entity m : toDiscard) {
            m.discard();
        }

        // Invalidate & remove Foxhole Relic Crates created during or after snap.dayNumber() to prevent item duplication
        List<CampaignSavedData.RelicCrateRecord> invalidCrates = new ArrayList<>();
        for (CampaignSavedData.RelicCrateRecord rec : data.getRelicCrates().values()) {
            if (rec.dayNumber() >= snap.dayNumber()) {
                invalidCrates.add(rec);
            }
        }
        for (CampaignSavedData.RelicCrateRecord rec : invalidCrates) {
            data.removeRelicCrate(rec.crateId());
            ServerLevel targetLvl = overworld;
            if (rec.dimensionId() != null && !rec.dimensionId().isEmpty()) {
                ResourceLocation dimRl = ResourceLocation.tryParse(rec.dimensionId());
                if (dimRl != null) {
                    ServerLevel byDim = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimRl));
                    if (byDim != null) targetLvl = byDim;
                }
            }
            BlockPos cpos = new BlockPos(rec.x(), rec.y(), rec.z());
            targetLvl.getChunk(cpos.getX() >> 4, cpos.getZ() >> 4);
            if (targetLvl.getBlockState(cpos).is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
                targetLvl.setBlock(cpos, Blocks.AIR.defaultBlockState(), 3);
            }
        }

        // Restore campaign clock, day number, core HP, and ledger
        overworld.setDayTime(snap.worldDayTime());
        overworld.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(true, server);
        overworld.getGameRules().getRule(GameRules.RULE_NATURAL_REGENERATION).set(false, server);
        data.setDayNumber(snap.dayNumber());
        data.setPhase(CampaignPhase.ACTIVE);
        data.setCoreHp(snap.coreMaxHp(), snap.coreMaxHp());
        long startCredits = StarfallConfig.get().core().startingCredits();
        Map<UUID, Long> restoredWallets = new LinkedHashMap<>(snap.playerCredits());
        for (ServerPlayer online : server.getPlayerList().getPlayers()) {
            restoredWallets.putIfAbsent(online.getUUID(), startCredits);
        }
        data.getLedger().restoreExact(
                restoredWallets,
                snap.teamTreasuryCredits(),
                snap.teamTechCores()
        );

        // Restore online players immediately (clearing any stale pending entry for them).
        // Preserve unconsumed earlier-day PendingRollback entries for players who stayed offline into a later day!
        for (Map.Entry<UUID, byte[]> entry : snap.copyPlayerNbtBytes().entrySet()) {
            UUID snapPlayer = entry.getKey();
            ServerPlayer online = server.getPlayerList().getPlayer(snapPlayer);
            if (online != null) {
                data.consumePendingRollback(snapPlayer);
                restoreSinglePlayerFromBytes(server, data, online, entry.getValue());
            } else {
                long snapCred = snap.playerCredits().getOrDefault(snapPlayer, startCredits);
                data.putPendingRollback(snapPlayer, new CampaignSavedData.PendingRollback(
                        snap.dayNumber(), snapCred, entry.getValue()
                ));
            }
        }

        SiteAnchor hq = data.getHqAnchor();
        if (hq != null) {
            for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
                sp.teleportTo(overworld, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, sp.getYRot(), sp.getXRot());
                sp.fallDistance = 0.0f;
            }
        }
        data.setDirty();

        for (DawnRestoreHook hook : DAWN_RESTORE_HOOKS) {
            hook.onDawnRestore(server, snap);
        }

        String msg = String.format(
                "§c[核心歸零回溯] §f核心能量歸零！已原地回溯至 Day %d 黎明 (06:00)，清除 %d 隻敵怪並還原玩家背包與帳本。",
                snap.dayNumber(), toDiscard.size()
        );
        broadcast(server, msg);
        return new ActionResult(true, msg);
    }

    public static void captureDawnSnapshot(MinecraftServer server, CampaignSavedData data, int dayNumber, long dawnWorldDayTime) {
        Map<UUID, byte[]> playerNbts = new LinkedHashMap<>();
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            byte[] encoded = encodePlayerSnapshot(sp);
            if (encoded != null) {
                playerNbts.put(sp.getUUID(), encoded);
            }
        }
        DawnSnapshot snap = new DawnSnapshot(
                dayNumber,
                dawnWorldDayTime,
                data.getCoreHp(),
                data.getCoreMaxHp(),
                data.getLedger().getTeamTreasuryCredits(),
                data.getLedger().getTeamTechCores(),
                data.getLedger().snapshotPlayerCredits(),
                playerNbts,
                data.getStructureRegistry().captureStructureStateTokens()
        );
        data.getDawnSnapshots().push(snap);
        DawnStructureRestoreService.captureDawn(server.overworld(), data, dayNumber);
        data.setDirty();
    }

    public static byte[] encodePlayerSnapshot(ServerPlayer sp) {
        CompoundTag root = new CompoundTag();
        ListTag invTag = new ListTag();
        sp.getInventory().save(invTag);
        root.put("inv", invTag);
        root.putInt("selectedSlot", sp.getInventory().selected);
        root.putFloat("health", sp.getHealth());
        root.putInt("xpLevel", sp.experienceLevel);
        root.putInt("totalXp", sp.totalExperience);
        root.putFloat("xpProgress", sp.experienceProgress);
        CompoundTag foodTag = new CompoundTag();
        sp.getFoodData().addAdditionalSaveData(foodTag);
        root.put("food", foodTag);

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            NbtIo.writeCompressed(root, baos);
            return baos.toByteArray();
        } catch (IOException ex) {
            return null;
        }
    }

    public static void restoreSinglePlayerFromBytes(
            MinecraftServer server,
            CampaignSavedData data,
            ServerPlayer sp,
            byte[] raw
    ) {
        if (raw == null || raw.length == 0) return;
        try (ByteArrayInputStream bais = new ByteArrayInputStream(raw)) {
            CompoundTag root = NbtIo.readCompressed(bais, NbtAccounter.unlimitedHeap());
            sp.getInventory().clearContent();
            sp.getInventory().load(root.getList("inv", Tag.TAG_COMPOUND));
            sp.getInventory().selected = Math.max(0, Math.min(8, root.getInt("selectedSlot")));
            sp.inventoryMenu.broadcastChanges();
            sp.setHealth(Math.max(1.0f, Math.min(sp.getMaxHealth(), root.getFloat("health"))));
            sp.experienceLevel = root.getInt("xpLevel");
            sp.totalExperience = root.getInt("totalXp");
            sp.experienceProgress = root.getFloat("xpProgress");
            if (root.contains("food", Tag.TAG_COMPOUND)) {
                sp.getFoodData().readAdditionalSaveData(root.getCompound("food"));
            }
            sp.removeAllEffects();
            SiteAnchor hq = data.getHqAnchor();
            if (hq != null) {
                ServerLevel ow = server.overworld();
                sp.teleportTo(ow, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, sp.getYRot(), sp.getXRot());
                sp.fallDistance = 0.0f;
            }
        } catch (IOException ignored) {
        }
    }

    private static void planCandidateSite(ServerLevel overworld, CampaignSavedData data, TerrainMode mode) {
        StarfallConfig.CoreRules cfg = StarfallConfig.get().core();
        TerrainGrid grid = BuildingEngineManager.createBackgroundTerrainGrid(overworld);
        TerrainSiteScanner.SiteCandidate cand = TerrainSiteScanner.findBestSite(
                overworld.getSeed(),
                data.getRerollNonce(),
                mode,
                cfg.citadelMinDistance(),
                cfg.citadelMaxDistance(),
                StarfallConfig.get().buildings(),
                grid
        );
        int y = sampleSurfaceY(overworld, cand.hq().x(), cand.hq().z(), mode);
        data.setHqAnchor(new SiteAnchor(cand.hq().x(), y, cand.hq().z()));
        data.setCitadelAnchor(cand.citadel());
    }

    private static int sampleSurfaceY(ServerLevel level, int x, int z, TerrainMode mode) {
        BuildingConfig bcfg = StarfallConfig.get().buildings();
        int minSafe = Math.max(bcfg.minCutY() + 2, level.getMinBuildHeight() + 4);
        if (mode == TerrainMode.SEA) {
            return Math.max(bcfg.seaDeckY(), minSafe);
        }
        level.getChunk(x >> 4, z >> 4);
        int h = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
        return Math.max(minSafe, h);
    }

    private static void buildCoreLandingPlatform(ServerLevel level, SiteAnchor hq) {
        BlockState padMat = Blocks.STONE_BRICKS.defaultBlockState();
        BlockState frameMat = Blocks.IRON_BLOCK.defaultBlockState();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                boolean border = Math.abs(dx) == 2 || Math.abs(dz) == 2;
                BlockPos floorPos = new BlockPos(hq.x() + dx, hq.y() - 1, hq.z() + dz);
                level.setBlock(floorPos, border ? frameMat : padMat, 3);
                for (int dy = 0; dy <= 3; dy++) {
                    BlockPos clearPos = new BlockPos(hq.x() + dx, hq.y() + dy, hq.z() + dz);
                    level.setBlock(clearPos, Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
        level.setBlock(new BlockPos(hq.x(), hq.y(), hq.z()), StarfallRegistry.BASTION_CORE.get().defaultBlockState(), 3);
    }

    private static void pushTextHud(MinecraftServer server, CampaignSavedData data) {
        DownedLogic downed = data.getDownedLogic();
        int downedCount = downed.listDowned().size();
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) {
            DownedLogic.DownedRecord selfDown = downed.getRecord(sp.getUUID());
            String line;
            if (selfDown != null) {
                int sec = Math.max(0, selfDown.bleedoutTicksRemaining / 20);
                int pct = Math.round(selfDown.reviveProgress * 100.0f);
                line = String.format("§c[倒地重傷] §f剩餘 %ds | 救援進度 %d%% | /starfall giveup 放棄", sec, pct);
            } else if (data.getPhase() == CampaignPhase.STAGING) {
                SiteAnchor hq = data.getHqAnchor();
                String coord = hq == null ? "?" : (hq.x() + "," + hq.y() + "," + hq.z());
                line = String.format("§b[選址待機] §f%s (%s) | 難度:%s | /starfall site confirm 定址",
                        data.getTerrainMode().zhLabel(), coord, data.getDifficulty().zhLabel());
            } else if (data.getPhase() == CampaignPhase.READY) {
                StructureRegistry.HqCompoundState hqState = data.getStructureRegistry().getHqState();
                if (hqState == null || !hqState.hqBuildComplete()) {
                    int pct = hqState == null ? 0 : hqState.progressPercent();
                    line = String.format("§b[基地施工中] §f%d%% (%s) | 完工後可啟動 Day 1",
                            pct, data.getTerrainMode().zhLabel());
                } else {
                    line = String.format("§e[核心待啟動] §f難度:%s | 右鍵核心或 /starfall core start 開始 Day 1",
                            data.getDifficulty().zhLabel());
                }
            } else {
                long credits = data.getLedger().getCredits(sp.getUUID());
                long cores = data.getLedger().getTeamTechCores();
                String pauseTag = data.getPhase() == CampaignPhase.PAUSED ? " §b[已暫停]" : "";
                String alertTag = downedCount > 0 ? (" §c[隊友倒地:" + downedCount + "]") : "";
                line = String.format("§fDay %d%s | 核心 %d/%d | 信用幣 %d | 科技核心 %d%s",
                        data.getDayNumber(), pauseTag, data.getCoreHp(), data.getCoreMaxHp(), credits, cores, alertTag);
            }
            sp.displayClientMessage(Component.literal(line), true);
        }
    }

    public static void broadcast(MinecraftServer server, String msg) {
        if (server == null) return;
        server.getPlayerList().broadcastSystemMessage(Component.literal(msg), false);
    }

    public static boolean isHostileEntity(Entity e) {
        if (e == null || e instanceof Player) return false;
        return (e instanceof Enemy) || (e.getType().getCategory() == MobCategory.MONSTER);
    }

    public static boolean isOverworldHostileFrozen(Level level) {
        if (!(level instanceof ServerLevel sl)) return false;
        CampaignSavedData data = CampaignSavedData.get(sl.getServer().overworld());
        if (data.getPendingDawnRestoreDay() > 0) return true;
        CampaignPhase p = data.getPhase();
        return p == CampaignPhase.STAGING || p == CampaignPhase.READY || p == CampaignPhase.PAUSED;
    }
}
