package com.starfall.bastion.companion;

import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Set;

/**
 * Lifecycle coordinator for Phase 5 companions, 5 base specialist merchants,
 * 6 class rigs, cold-restart UUID rebinding, and core_zero dawn rollback (`day_<N>_phase5.bin`).
 */
public final class CompanionAndMerchantManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallPhase5");
    private static int tickCounter = 0;
    private static volatile double lastTickMs = 0.0;

    private CompanionAndMerchantManager() {}

    public static double getLastTickMs() {
        return lastTickMs;
    }

    public static void onServerStarted(ServerStartedEvent event) {
        tickCounter = 0;
        CompanionAiService.resetRuntime();
        ServerLevel ow = event.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs != null && hqs.hqBuildComplete()) {
            BaseMerchantService.ensureAllMerchants(ow, data);
            CompanionAiService.rebindOrRespawnLoaded(ow, data);
        }
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        CompanionAiService.resetRuntime();
        BaseMerchantService.resetRuntime();
    }

    public static void onConfigReloaded(MinecraftServer srv) {
        if (srv == null) return;
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) return;
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs != null && hqs.hqBuildComplete()) {
            BaseMerchantService.ensureAllMerchants(ow, data);
            CompanionAiService.refreshAllLiveAttributes(ow, data);
        }
        syncOnlinePlayerClasses(srv, data);
    }

    private static void syncOnlinePlayerClasses(MinecraftServer srv, CampaignSavedData data) {
        for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
            ClassLoadoutAndRefillService.syncPlayerClass(sp, data);
        }
    }

    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel ow) || ow != ow.getServer().overworld()) return;
        Entity e = event.getEntity();
        CampaignSavedData data = CampaignSavedData.get(ow);
        CompanionAndMerchantStore store = data.getCompanionStore();
        if (store.consumePendingDiscardUuid(e.getUUID().toString())) {
            e.discard();
            event.setCanceled(true);
            data.setDirty();
            return;
        }
        if (CompanionAiService.isCompanionEntity(e)) {
            if (e.getTags().contains(CompanionAiService.TAG_SPAWNING)) {
                CompanionAiService.assignAllyTeam(ow, e);
                return;
            }
            String cid = CompanionAiService.extractCompanionId(e);
            CompanionAndMerchantStore.CompanionRecord rec = cid != null ? store.getCompanion(cid) : null;
            if (rec == null || !rec.alive) {
                e.discard();
                event.setCanceled(true);
                return;
            }
            if (!rec.entityUuid.isBlank() && !rec.entityUuid.equalsIgnoreCase(e.getUUID().toString())) {
                e.discard();
                event.setCanceled(true);
                return;
            }
            rec.entityUuid = e.getUUID().toString();
            // Do NOT teleport synchronously inside EntityJoinLevelEvent (pass allowTeleport=false)
            if (e instanceof net.minecraft.world.entity.Mob cMob) {
                NpcCombatNormalizer.applyCombatSoldier(cMob);
            }
            CompanionAiService.syncCompanionOwnerAndDawnState(ow, e, rec, false);
            CompanionAiService.assignAllyTeam(ow, e);
        } else if (BaseMerchantService.isMerchantEntity(e)) {
            if (e instanceof net.minecraft.world.entity.Mob mMob) {
                NpcCombatNormalizer.applyImmortalService(mMob);
            }
            if (e.getTags().contains(BaseMerchantService.TAG_MERCHANT_SPAWNING)) {
                CompanionAiService.assignAllyTeam(ow, e);
                return;
            }
            String mid = BaseMerchantService.extractMerchantId(e);
            CompanionAndMerchantStore.MerchantRecord mrec = mid != null ? store.getMerchant(mid) : null;
            if (mrec != null && !mrec.entityUuid.isBlank() && !mrec.entityUuid.equalsIgnoreCase(e.getUUID().toString())) {
                e.discard();
                event.setCanceled(true);
                return;
            }
            CompanionAiService.assignAllyTeam(ow, e);
        }
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) return;

        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) return;

        tickCounter++;
        long t0 = System.nanoTime();
        boolean paused = (data.getPhase() == CampaignPhase.PAUSED);

        long tMerch = 0L, tComp = 0L;
        long m0 = System.nanoTime();
        if (tickCounter % 200 == 0) {
            BaseMerchantService.ensureAllMerchantsFast(ow, data);
        } else if (tickCounter % 200 == 100) {
            CompanionAiService.rebindOrRespawnLoadedFast(ow, data);
        } else if (tickCounter % 20 == 0) {
            BaseMerchantService.tickMerchants(ow, data);
        }
        if (tickCounter % 60 == 0) {
            for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
                ClassLoadoutAndRefillService.tickActivePassives(sp);
            }
        }
        tMerch = System.nanoTime() - m0;

        long c0 = System.nanoTime();
        CompanionAiService.tickCompanions(srv, ow, data, tickCounter, paused);
        tComp = System.nanoTime() - c0;

        lastTickMs = (System.nanoTime() - t0) / 1_000_000.0;
        if (lastTickMs > 2.5) {
            LOGGER.warn("[StarfallPhase5] Slow tick #{} total={}ms (merch={}ms, comp={}ms)",
                    tickCounter,
                    String.format("%.3f", lastTickMs),
                    String.format("%.3f", tMerch / 1_000_000.0),
                    String.format("%.3f", tComp / 1_000_000.0));
        }
    }

    // --- Dawn Snapshot Capture & Core-Zero Rollback ---

    public static void captureDawn(ServerLevel ow, CampaignSavedData data, int dayNumber) {
        try {
            CompanionAndMerchantStore store = data.getCompanionStore();
            // Flush live companion coordinates & HP into store before snapshot
            for (CompanionAndMerchantStore.CompanionRecord r : store.allCompanions()) {
                if (!r.alive) continue;
                Entity e = CompanionAiService.findEntity(ow, r);
                if (e != null) {
                    r.x = e.getX();
                    r.y = e.getY();
                    r.z = e.getZ();
                    if (e instanceof net.minecraft.world.entity.LivingEntity le) {
                        r.hp = le.getHealth();
                    }
                }
            }
            int keepDays = StarfallConfig.get().core().dawnSnapshotKeepDays();
            DawnDiffCodec.writePhase5DayBytesAndPrune(
                    DawnStructureRestoreService.getDawnDir(ow.getServer()),
                    dayNumber,
                    store.toCompressedBytes(),
                    keepDays
            );
        } catch (Exception ex) {
            LOGGER.warn("[StarfallPhase5] Failed capturing dawn snapshot: {}", ex.toString());
        }
    }

    public static void restoreDawn(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int dayNumber) {
        try {
            byte[] raw = DawnDiffCodec.readPhase5DayBytes(DawnStructureRestoreService.getDawnDir(srv), dayNumber);
            CompanionAndMerchantStore cur = data.getCompanionStore();
            if (raw == null || raw.length == 0) {
                LOGGER.warn("[StarfallPhase5] Missing dawn phase5 snapshot for day {}; skipping companion rollback.", dayNumber);
                return;
            }

            CompanionAndMerchantStore dawn = new CompanionAndMerchantStore();
            dawn.loadCompressedBytes(raw);

            Set<String> dawnCompanionIds = new HashSet<>();
            for (CompanionAndMerchantStore.CompanionRecord dc : dawn.allCompanions()) {
                if (dc.alive) dawnCompanionIds.add(dc.id);
            }

            // Discard any post-dawn companions (including unloaded via pendingDiscardUuids)
            for (CompanionAndMerchantStore.CompanionRecord c : cur.allCompanions()) {
                if (!dawnCompanionIds.contains(c.id)) {
                    CompanionAiService.discardCompanionEntity(ow, dawn, c);
                }
            }
            // Discard stray loaded companion entities not in dawn snapshot
            for (Entity e : ow.getAllEntities()) {
                if (!CompanionAiService.isCompanionEntity(e)) continue;
                String cid = CompanionAiService.extractCompanionId(e);
                if (cid == null || !dawnCompanionIds.contains(cid)) {
                    e.discard();
                }
            }

            // Preserve existing live merchant UUID bindings so merchants are never duplicated or lost
            for (CompanionAndMerchantStore.MerchantRecord dm : dawn.allMerchants()) {
                CompanionAndMerchantStore.MerchantRecord cm = cur.getMerchant(dm.merchantId);
                if (cm != null && cm.entityUuid != null && !cm.entityUuid.isBlank()) {
                    dm.entityUuid = cm.entityUuid;
                }
            }

            cur.copyFrom(dawn);
            CompanionAiService.resetRuntime();
            BaseMerchantService.resetRuntime();

            // Re-sync/respawn dawn-alive companions whose chunks are loaded
            for (CompanionAndMerchantStore.CompanionRecord r : cur.allCompanions()) {
                if (!r.alive) continue;
                Entity existing = CompanionAiService.findEntity(ow, r);
                if (existing != null) {
                    // Refresh owner entity tags in case ownership was transferred post-dawn
                    for (String t : new java.util.ArrayList<>(existing.getTags())) {
                        if (t.startsWith(CompanionAiService.TAG_OWNER_PREFIX)) {
                            existing.removeTag(t);
                        }
                    }
                    existing.addTag(CompanionAiService.TAG_OWNER_PREFIX + r.ownerUuid);
                    existing.teleportTo(ow, r.x, r.y, r.z, Set.of(), existing.getYRot(), existing.getXRot());
                    existing.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
                    existing.fallDistance = 0.0f;
                    if (existing instanceof net.minecraft.world.entity.LivingEntity le) {
                        le.setHealth(Math.max(1.0f, Math.min(le.getMaxHealth(), r.hp)));
                    }
                    r.needsRespawn = false;
                } else {
                    r.needsRespawn = true;
                }
            }
            CompanionAiService.rebindOrRespawnLoaded(ow, data);
            BaseMerchantService.ensureAllMerchants(ow, data);
            // Sync online players' Curios class_rig item, tags, and permanent modifiers to rolled-back dawn class
            syncOnlinePlayerClasses(srv, data);
            data.setDirty();
        } catch (Exception ex) {
            LOGGER.warn("[StarfallPhase5] Failed restoring dawn snapshot: {}", ex.toString());
        }
    }
}
