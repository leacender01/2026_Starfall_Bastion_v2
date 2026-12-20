package com.starfall.bastion.companion;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.core.SpawnSuppressionHandler;
import com.starfall.bastion.defense.MffsAllyFilter;
import com.starfall.bastion.defense.MffsShieldService;
import com.starfall.bastion.logistics.ConvoyRoadGraph;
import com.starfall.bastion.logistics.HqAStarPlanner;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.PlayerFleetService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import com.tacz.guns.api.event.common.EntityHurtByGunEvent;
import com.tacz.guns.api.event.common.EntityKillByGunEvent;
import com.tacz.guns.entity.EntityKineticBullet;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.TicketType;
import net.neoforged.fml.LogicalSide;
import net.neoforged.neoforge.common.NeoForge;
import org.apache.commons.lang3.tuple.Pair;
import net.neoforged.neoforge.common.damagesource.DamageContainer;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Automated Phase 5 real-world NeoForge selftest runner for isolated probe servers.
 * Stages: plains_part1, plains_part2_restart, mountain, sea.
 */
public final class Phase5WorldSelftest {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallSelftest");
    private static final UUID PROBE_A_UUID = UUID.fromString("00000000-0000-4000-8000-00000000a501");
    private static final UUID PROBE_B_UUID = UUID.fromString("00000000-0000-4000-8000-00000000a502");

    private static PendingRun pending = null;
    private static PendingBudgetCheck pendingBudget = null;

    private static final class PendingBudgetCheck {
        final CommandSourceStack src;
        final String stage;
        final boolean prevAllPass;
        final List<Map<String, Object>> checks;
        final Zombie liveTarget;
        final float liveTargetHpStart;
        int ticksSeen = 0;
        double warmupMaxMs = 0.0;
        double steadyMaxMs = 0.0;
        double steadySumMs = 0.0;
        int steadyCount = 0;

        PendingBudgetCheck(CommandSourceStack src, String stage, boolean prevAllPass, List<Map<String, Object>> checks, Zombie liveTarget, float liveTargetHpStart) {
            this.src = src;
            this.stage = stage;
            this.prevAllPass = prevAllPass;
            this.checks = checks;
            this.liveTarget = liveTarget;
            this.liveTargetHpStart = liveTargetHpStart;
        }
    }

    private static final class PendingRun {
        final CommandSourceStack src;
        final String stage;
        final TerrainMode mode;
        int ticksWaited = 0;

        PendingRun(CommandSourceStack src, String stage, TerrainMode mode) {
            this.src = src;
            this.stage = stage;
            this.mode = mode;
        }
    }

    private Phase5WorldSelftest() {}

    public static int start(CommandSourceStack src, String rawStage) {
        pendingBudget = null;
        String stage = (rawStage == null || rawStage.isBlank()) ? "plains_part1" : rawStage.trim().toLowerCase();
        MinecraftServer srv = src.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);

        TerrainMode mode = TerrainMode.PLAINS;
        if ("mountain".equals(stage)) mode = TerrainMode.MOUNTAIN;
        else if ("sea".equals(stage)) mode = TerrainMode.SEA;

        if ("plains_part2_restart".equals(stage)) {
            SiteAnchor hq = data.getHqAnchor();
            if (hq != null) {
                ChunkPos cp = new ChunkPos(hq.x() >> 4, hq.z() >> 4);
                ow.getChunkSource().addRegionTicket(TicketType.FORCED, cp, 8, cp);
                for (CompanionAndMerchantStore.MerchantRecord m : data.getCompanionStore().allMerchants()) {
                    ChunkPos mcp = new ChunkPos(((int) Math.floor(m.anchorX)) >> 4, ((int) Math.floor(m.anchorZ)) >> 4);
                    ow.getChunkSource().addRegionTicket(TicketType.FORCED, mcp, 2, mcp);
                }
            }
            pending = new PendingRun(src, stage, mode);
            return 1;
        }

        data.setDifficulty(DifficultyId.STANDARD);
        CoreCampaignManager.rerollSite(srv, mode);
        var confirmRes = CoreCampaignManager.confirmSite(srv);
        if (!confirmRes.ok()) {
            writeAndEmit(src, stage, false, List.of(check("confirmSite", false, confirmRes.message())));
            return 0;
        }
        CoreCampaignManager.startCampaign(srv);
        pending = new PendingRun(src, stage, mode);
        return 1;
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        if (pendingBudget != null) {
            pendingBudget.ticksSeen++;
            double curMs = CompanionAndMerchantManager.getLastTickMs();
            if (pendingBudget.ticksSeen <= 6) {
                if (curMs > pendingBudget.warmupMaxMs) pendingBudget.warmupMaxMs = curMs;
            } else {
                pendingBudget.steadyCount++;
                pendingBudget.steadySumMs += curMs;
                if (curMs > pendingBudget.steadyMaxMs) pendingBudget.steadyMaxMs = curMs;
            }
            if (pendingBudget.steadyCount >= 20) {
                PendingBudgetCheck bc = pendingBudget;
                pendingBudget = null;
                boolean liveBulletHit = true;
                String hitDetail = "no_target";
                if (bc.liveTarget != null) {
                    float hpNow = bc.liveTarget.isAlive() ? bc.liveTarget.getHealth() : 0.0f;
                    liveBulletHit = hpNow < bc.liveTargetHpStart;
                    hitDetail = String.format("targetHp=%.1f->%.1f", bc.liveTargetHpStart, hpNow);
                    bc.liveTarget.discard();
                }
                double avgMs = bc.steadySumMs / Math.max(1, bc.steadyCount);
                boolean budgetOk = bc.steadyMaxMs < 3.0 && avgMs < 1.0 && liveBulletHit;
                bc.checks.add(check("tick_budget_under_3ms", budgetOk,
                        String.format("steadyTicks=%d steadyMaxMs=%.3f steadyAvgMs=%.3f warmupMaxMs=%.3f lastTickMs=%.3f %s",
                                bc.steadyCount, bc.steadyMaxMs, avgMs, bc.warmupMaxMs, curMs, hitDetail)));
                CampaignSavedData.get(event.getServer().overworld()).setDirty();
                writeAndEmit(bc.src, bc.stage, bc.prevAllPass && budgetOk, bc.checks);
            }
            return;
        }
        PendingRun run = pending;
        if (run == null) return;
        run.ticksWaited++;
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if ("plains_part2_restart".equals(run.stage)) {
            boolean allLoaded = true;
            for (CompanionAndMerchantStore.MerchantRecord m : data.getCompanionStore().allMerchants()) {
                long ck = ChunkPos.asLong(((int) Math.floor(m.anchorX)) >> 4, ((int) Math.floor(m.anchorZ)) >> 4);
                if (!ow.areEntitiesLoaded(ck)) allLoaded = false;
            }
            if (!allLoaded && run.ticksWaited < 100) return;
            if (run.ticksWaited < 10) return;
            pending = null;
            runRestartVerify(run.src, srv, ow, data);
            return;
        }
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs != null && !hqs.hqBuildComplete()) {
            BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());
        }
        if (hqs == null || !hqs.hqBuildComplete()) {
            if (run.ticksWaited > 2400) {
                pending = null;
                writeAndEmit(run.src, run.stage, false, List.of(check("hq_build_complete", false, "timeout")));
            }
            return;
        }
        pending = null;
        runMainSuite(run.src, srv, ow, data, run.stage, run.mode);
    }

    private static void runMainSuite(
            CommandSourceStack src, MinecraftServer srv, ServerLevel ow,
            CampaignSavedData data, String stage, TerrainMode mode
    ) {
        List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;
        SiteAnchor hq = data.getHqAnchor();
        FakePlayer pA = FakePlayerFactory.get(ow, new GameProfile(PROBE_A_UUID, "Phase5ProbeA"));
        FakePlayer pB = FakePlayerFactory.get(ow, new GameProfile(PROBE_B_UUID, "Phase5ProbeB"));
        pA.moveTo(hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, 0.0f, 0.0f);
        pB.moveTo(hq.x() + 3.5, hq.y() + 1.0, hq.z() + 0.5, 0.0f, 0.0f);
        pA.getInventory().clearContent();
        pB.getInventory().clearContent();

        // Check 1: suppressHostileMonsters remains true
        try {
            boolean ok = SpawnSuppressionHandler.isSuppressingHostileMonsters()
                    && StarfallConfig.get().spawns().suppressHostileMonsters();
            checks.add(check("suppress_hostile_monsters_true", ok, "suppress=" + ok));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("suppress_hostile_monsters_true", false, t.toString()));
            allPass = false;
        }

        // Check 2: 5 merchants spawned safely outside HQ internal roads, invulnerable, zero drops, snap-back
        try {
            BaseMerchantService.ensureAllMerchants(ow, data);
            CompanionAndMerchantStore store = data.getCompanionStore();
            ConvoyRoadGraph graph = SupplyConvoyManager.getRoadGraph(data);
            Set<Long> roadCells = graph != null ? graph.collectHqRoadCells2m() : Set.of();

            int found = 0;
            int liveEntities = 0;
            boolean noneOnRoad = true;
            boolean invulnAndNoDrop = true;
            for (String mid : StarfallConfig.get().merchants().merchants().keySet()) {
                CompanionAndMerchantStore.MerchantRecord m = store.getMerchant(mid);
                if (m == null) continue;
                found++;
                long rk = HqAStarPlanner.packGridCell(m.anchorX, m.anchorZ);
                if (roadCells.contains(rk)) noneOnRoad = false;
                if (m.entityUuid != null && !m.entityUuid.isBlank()) {
                    Entity me = ow.getEntity(UUID.fromString(m.entityUuid));
                    if (me instanceof LivingEntity le && le.isAlive()) {
                        liveEntities++;
                        // Attack event canceled
                        AttackEntityEvent atk = new AttackEntityEvent(pA, me);
                        NeoForge.EVENT_BUS.post(atk);
                        if (!atk.isCanceled()) invulnAndNoDrop = false;
                        // LivingDrops event canceled
                        LivingDropsEvent drops = new LivingDropsEvent(le, ow.damageSources().generic(), new ArrayList<>(), false);
                        NeoForge.EVENT_BUS.post(drops);
                        if (!drops.isCanceled()) invulnAndNoDrop = false;
                        // Push & snap-back check
                        me.teleportTo(m.anchorX + 5.0, m.anchorY, m.anchorZ + 5.0);
                        BaseMerchantService.tickMerchants(ow, data);
                        if (me.distanceToSqr(m.anchorX, m.anchorY, m.anchorZ) > 2.5) {
                            invulnAndNoDrop = false;
                        }
                        // InteractSpecific (real client packet path!) + trailing Interact both block EasyNPC UI
                        PlayerInteractEvent.EntityInteractSpecific eis = new PlayerInteractEvent.EntityInteractSpecific(
                                pA, InteractionHand.MAIN_HAND, me, new net.minecraft.world.phys.Vec3(0.0, 1.0, 0.0));
                        NeoForge.EVENT_BUS.post(eis);
                        if (!eis.isCanceled() || eis.getCancellationResult() != net.minecraft.world.InteractionResult.CONSUME) invulnAndNoDrop = false;
                        PlayerInteractEvent.EntityInteract ei = new PlayerInteractEvent.EntityInteract(pA, InteractionHand.MAIN_HAND, me);
                        NeoForge.EVENT_BUS.post(ei);
                        if (!ei.isCanceled()) invulnAndNoDrop = false;
                    }
                }
            }
            boolean ok = found == 5 && liveEntities == 5 && noneOnRoad && invulnAndNoDrop;
            checks.add(check("five_merchants_safe_invuln_snapback", ok,
                    "found=" + found + " live=" + liveEntities + " noneOnRoad=" + noneOnRoad + " invuln=" + invulnAndNoDrop));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("five_merchants_safe_invuln_snapback", false, t.toString()));
            allPass = false;
        }

        // Check 3: Independent per-player companion caps, 6-role spawn, personal-only credit & alloy billing, transfer
        String dawnCompId = "";
        String postDawnCompId = "";
        try {
            // Upgrade barracks_quarters to T3 (per-player cap = 5) so we can verify multi-role & cap logic cleanly
            StructureRegistry.StructureEntry br = data.getStructureRegistry().findBySlot("barracks_quarters");
            if (br != null) {
                data.getStructureRegistry().register(br.withProgress(br.totalBlocks(), br.totalBlocks(), StructureRegistry.BuildState.COMPLETED, true, 3));
            }
            // Give pA personal credits + alloy; give pB personal credits + alloy
            data.getLedger().grantCredits(PROBE_A_UUID, 600L);
            data.getLedger().grantCredits(PROBE_B_UUID, 400L);
            data.getLedger().grantTeamTreasuryCredits(500L);
            Item alloyItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("starfall_bastion:refined_alloy_ingot"));
            pA.getInventory().add(new ItemStack(alloyItem, 12));
            pB.getInventory().add(new ItemStack(alloyItem, 6));

            // Hire 5 roles for pA (rifleman, heavy, at, medic, marksman)
            var h1 = CompanionAiService.hireCompanion(pA, "rifleman");
            var h2 = CompanionAiService.hireCompanion(pA, "heavy");
            var h3 = CompanionAiService.hireCompanion(pA, "at");
            var h4 = CompanionAiService.hireCompanion(pA, "medic");
            var h5 = CompanionAiService.hireCompanion(pA, "marksman");
            // 6th hire for pA should fail due to personal cap 5/5!
            var h6Fail = CompanionAiService.hireCompanion(pA, "sapper");
            // pB should STILL be able to hire sapper independently (0/5 -> 1/5)!
            var hB = CompanionAiService.hireCompanion(pB, "sapper");
            // Verify treasury untouched by personal-only companion hiring
            boolean treasuryIntact = data.getLedger().getTeamTreasuryCredits() == 500L;
            boolean ok = h1.ok() && h2.ok() && h3.ok() && h4.ok() && h5.ok()
                    && !h6Fail.ok() && hB.ok() && treasuryIntact
                    && data.getCompanionStore().countAliveByOwner(PROBE_A_UUID) == 5
                    && data.getCompanionStore().countAliveByOwner(PROBE_B_UUID) == 1;
            var pAList = data.getCompanionStore().listCompanionsByOwner(PROBE_A_UUID);
            if (!pAList.isEmpty()) dawnCompId = pAList.get(0).id;
            checks.add(check("independent_caps_six_roles_personal_billing", ok,
                    "pA=" + data.getCompanionStore().countAliveByOwner(PROBE_A_UUID)
                            + " pB=" + data.getCompanionStore().countAliveByOwner(PROBE_B_UUID)
                            + " capBlocked=" + (!h6Fail.ok()) + " treasury=" + data.getLedger().getTeamTreasuryCredits()));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("independent_caps_six_roles_personal_billing", false, t.toString()));
            allPass = false;
        }

        // Check 4: Live TaCZ EntityKineticBullet firing + 100% zero friendly fire + AT zero block break
        try {
            List<CompanionAndMerchantStore.CompanionRecord> pAComps = data.getCompanionStore().listCompanionsByOwner(PROBE_A_UUID);
            Zombie target = EntityType.ZOMBIE.create(ow);
            int bulletsSpawned = 0;
            boolean ffBlocked = true;
            if (target != null && !pAComps.isEmpty()) {
                target.moveTo(pA.getX() + 18.0, pA.getY(), pA.getZ(), 0.0f, 0.0f);
                target.setHealth(target.getMaxHealth());
                ow.addFreshEntity(target);
                CompanionConfig cCfg = StarfallConfig.get().companions();
                for (CompanionAndMerchantStore.CompanionRecord cr : pAComps) {
                    Entity ent = CompanionAiService.findEntity(ow, cr);
                    CompanionConfig.RoleDef role = cCfg.role(cr.roleId);
                    if (ent instanceof Mob mob && role != null) {
                        if (CompanionAiService.fireTaCZBullet(ow, mob, target, role)) {
                            bulletsSpawned++;
                        }
                    }
                }
                // Verify friendly fire canceled (companion bullet -> player & player -> companion)
                Entity compEnt = CompanionAiService.findEntity(ow, pAComps.get(0));
                if (compEnt instanceof LivingEntity compLe) {
                    LivingDamageEvent.Pre playerToComp = new LivingDamageEvent.Pre(compLe, new DamageContainer(ow.damageSources().playerAttack(pA), 15.0f));
                    NeoForge.EVENT_BUS.post(playerToComp);
                    if (playerToComp.getNewDamage() > 0.0f) ffBlocked = false;

                    LivingDamageEvent.Pre compToPlayer = new LivingDamageEvent.Pre(pA, new DamageContainer(ow.damageSources().mobAttack(compLe), 15.0f));
                    NeoForge.EVENT_BUS.post(compToPlayer);
                    if (compToPlayer.getNewDamage() > 0.0f) ffBlocked = false;

                    // Regression R4: also test EntityHurtByGunEvent.Pre friendly-fire blocking directly
                    EntityKineticBullet ffBullet = new EntityKineticBullet(EntityKineticBullet.TYPE, ow);
                    ffBullet.addTag(CompanionAiService.TAG_FRIENDLY_PROJ);
                    EntityHurtByGunEvent.Pre gunFf = new EntityHurtByGunEvent.Pre(
                            ffBullet, pA, compLe,
                            ResourceLocation.parse("tacz:m4a1"), ResourceLocation.parse("tacz:m4a1_default"),
                            12.0f, Pair.of(ow.damageSources().generic(), ow.damageSources().generic()),
                            false, 1.0f, LogicalSide.SERVER
                    );
                    NeoForge.EVENT_BUS.post(gunFf);
                    if (!gunFf.isCanceled() || gunFf.getBaseAmount() > 0.0f) ffBlocked = false;
                    ffBullet.discard();
                }
                // Clean up bullets & target; verify headShot multiplier >= 1.0f (R2 CRITICAL regression)
                java.lang.reflect.Field fHs = EntityKineticBullet.class.getDeclaredField("headShot");
                fHs.setAccessible(true);
                int bulletsChecked = 0;
                boolean headShotOk = true;
                AABB clearBox = new AABB(pA.getX() - 60, pA.getY() - 20, pA.getZ() - 60, pA.getX() + 60, pA.getY() + 20, pA.getZ() + 60);
                for (EntityKineticBullet b : ow.getEntitiesOfClass(EntityKineticBullet.class, clearBox)) {
                    if (b.getTags().contains(CompanionAiService.TAG_FRIENDLY_PROJ)) {
                        bulletsChecked++;
                        float hs = fHs.getFloat(b);
                        if (hs < 1.0f) headShotOk = false;
                    }
                    b.discard();
                }
                if (bulletsChecked == 0) headShotOk = false;
                ffBlocked &= headShotOk;
                target.discard();
            }
            boolean ok = bulletsSpawned >= 5 && ffBlocked;
            checks.add(check("live_tacz_bullets_and_zero_friendly_fire", ok,
                    "bulletsSpawned=" + bulletsSpawned + " ffAndHsOk=" + ffBlocked));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("live_tacz_bullets_and_zero_friendly_fire", false, t.toString()));
            allPass = false;
        }

        // Check 5: Real-client EntityInteractSpecific toggles Follow/Hold ONCE (no double-toggle!) + OFF_HAND injector + Recall cooldown + MFFS pass-through
        try {
            List<CompanionAndMerchantStore.CompanionRecord> pAComps = data.getCompanionStore().listCompanionsByOwner(PROBE_A_UUID);
            boolean toggleOk = false;
            boolean offhandReviveOk = false;
            boolean recallCdOk = false;
            boolean mffsOk = false;
            if (!pAComps.isEmpty()) {
                CompanionAndMerchantStore.CompanionRecord cr = pAComps.get(0);
                Entity ent = CompanionAiService.findEntity(ow, cr);
                if (ent != null) {
                    // Same tick: EntityInteractSpecific followed by trailing EntityInteract MUST toggle ONCE (FOLLOW -> HOLD)
                    PlayerInteractEvent.EntityInteractSpecific eis = new PlayerInteractEvent.EntityInteractSpecific(
                            pA, InteractionHand.MAIN_HAND, ent, new net.minecraft.world.phys.Vec3(0.0, 1.0, 0.0));
                    NeoForge.EVENT_BUS.post(eis);
                    PlayerInteractEvent.EntityInteract ei = new PlayerInteractEvent.EntityInteract(pA, InteractionHand.MAIN_HAND, ent);
                    NeoForge.EVENT_BUS.post(ei);
                    toggleOk = eis.isCanceled() && ei.isCanceled()
                            && cr.order == CompanionAndMerchantStore.CompanionOrder.HOLD;

                    // Test downed OFF_HAND SELF_REVIVE_INJECTOR aimed at companion (after clearing per-tick dedup via resetRuntime)
                    CompanionAiService.resetRuntime();
                    pA.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
                    pA.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(StarfallRegistry.SELF_REVIVE_INJECTOR.get(), 1));
                    data.getDownedLogic().enterDowned(PROBE_A_UUID, 1500, pA.getBlockX(), pA.getBlockY(), pA.getBlockZ());
                    PlayerInteractEvent.EntityInteractSpecific downEis = new PlayerInteractEvent.EntityInteractSpecific(
                            pA, InteractionHand.MAIN_HAND, ent, new net.minecraft.world.phys.Vec3(0.0, 1.0, 0.0));
                    NeoForge.EVENT_BUS.post(downEis);
                    offhandReviveOk = !data.getDownedLogic().isDowned(PROBE_A_UUID)
                            && pA.getOffhandItem().isEmpty()
                            && downEis.isCanceled();
                    pA.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);

                    // Toggle back to FOLLOW (separate tick state cleared)
                    CompanionAiService.resetRuntime();
                    PlayerInteractEvent.EntityInteractSpecific eis2 = new PlayerInteractEvent.EntityInteractSpecific(
                            pA, InteractionHand.MAIN_HAND, ent, new net.minecraft.world.phys.Vec3(0.0, 1.0, 0.0));
                    NeoForge.EVENT_BUS.post(eis2);
                    toggleOk &= (cr.order == CompanionAndMerchantStore.CompanionOrder.FOLLOW);
                    mffsOk = MffsAllyFilter.isFriendlyPassThrough(ent);
                }
                var r1 = CompanionAiService.recallOwnerSquad(pA, false);
                var r2 = CompanionAiService.recallOwnerSquad(pA, false);
                recallCdOk = r1.ok() && !r2.ok();
            }
            boolean ok = toggleOk && offhandReviveOk && recallCdOk && mffsOk;
            checks.add(check("companion_interact_recall_mffs_passthrough", ok,
                    "toggle=" + toggleOk + " offhandRevive=" + offhandReviveOk + " recallCd=" + recallCdOk + " mffsPass=" + mffsOk));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("companion_interact_recall_mffs_passthrough", false, t.toString()));
            allPass = false;
        }

        // Check 6: AI Medic downed revive hook (50% HP, 0 cost)
        try {
            long credsBefore = data.getLedger().getCredits(PROBE_A_UUID);
            data.getDownedLogic().enterDowned(PROBE_A_UUID, 1500, pA.getBlockX(), pA.getBlockY(), pA.getBlockZ());
            boolean done = false;
            float targetHp = pA.getMaxHealth() * StarfallConfig.get().companions().medicReviveHealRatio();
            for (int i = 0; i < 6 && !done; i++) {
                done = DownedAndRelicManager.aiMedicReviveStep(pA, 0.2f, targetHp);
            }
            boolean revived = done && !data.getDownedLogic().isDowned(PROBE_A_UUID)
                    && pA.getHealth() >= targetHp - 0.1f
                    && data.getLedger().getCredits(PROBE_A_UUID) == credsBefore;
            checks.add(check("ai_medic_downed_rescue_50pct_zero_cost", revived,
                    "done=" + done + " hp=" + pA.getHealth() + " target=" + targetHp));
            allPass &= revived;
        } catch (Throwable t) {
            checks.add(check("ai_medic_downed_rescue_50pct_zero_cost", false, t.toString()));
            allPass = false;
        }

        // Check 7: Merchant 3-resource billing split (personal-only refuses treasury; team_split uses treasury; banned jet rejected)
        try {
            // Reset pA personal credits to 20, treasury = 200, tech cores = 2, alloy = 5
            long curP = data.getLedger().getCredits(PROBE_A_UUID);
            if (curP > 0) data.getLedger().spendCredits(PROBE_A_UUID, curP);
            data.getLedger().grantCredits(PROBE_A_UUID, 20L);
            long treasBefore = data.getLedger().getTeamTreasuryCredits();
            data.getLedger().grantTechCores(2L);
            // gunsmith m4a1 (95 personal-only) MUST fail even though treasury has 500!
            var pOnlyFail = BaseMerchantService.executeBuy(pA, "gunsmith", "m4a1");
            // quartermaster foxhole_crate (35 team_split) MUST succeed using 20 personal + 15 treasury!
            var splitOk = BaseMerchantService.executeBuy(pA, "quartermaster", "foxhole_crate");
            boolean treasDeducted = (treasBefore - data.getLedger().getTeamTreasuryCredits()) == 15L;
            boolean ok = !pOnlyFail.ok() && splitOk.ok() && treasDeducted && data.getLedger().getCredits(PROBE_A_UUID) == 0L;
            checks.add(check("merchant_personal_vs_teamsplit_billing", ok,
                    "personalFail=" + (!pOnlyFail.ok()) + " splitOk=" + splitOk.ok() + " treasDelta=" + (treasBefore - data.getLedger().getTeamTreasuryCredits())));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("merchant_personal_vs_teamsplit_billing", false, t.toString()));
            allPass = false;
        }

        // Check 8: 6 Class Rigs equip into Curios class_rig + Smart Refill exact delta & 0-cost repeat
        try {
            // Check 8: 6 Class Rigs equip into Curios class_rig (STRICT: eq must be non-empty!) + Smart Refill delta
            boolean all6Ok = true;
            String rigDetail = "";
            for (String cid : List.of("rifleman", "heavy", "at", "medic", "marksman", "sapper")) {
                var r = ClassLoadoutAndRefillService.switchClass(pA, cid, true);
                String eq = ClassLoadoutAndRefillService.readEquippedRigItemId(pA);
                String expected = StarfallConfig.get().merchants().classRig(cid).rigItemId();
                if (!r.ok() || eq.isEmpty() || !expected.equals(eq)) {
                    all6Ok = false;
                    rigDetail = cid + ":eq='" + eq + "',exp='" + expected + "'";
                }
            }
            // Give pA M4A1 + 500 personal credits; run smart refill twice
            Item gunItem = BuiltInRegistries.ITEM.get(ResourceLocation.parse("tacz:modern_kinetic_gun"));
            ItemStack m4 = new ItemStack(gunItem, 1);
            CompoundTag gt = new CompoundTag();
            gt.putString("GunId", "tacz:m4a1");
            gt.putInt("GunCurrentAmmoCount", 30);
            gt.putString("GunFireMode", "AUTO");
            gt.putBoolean("HasBulletInBarrel", true);
            m4.set(DataComponents.CUSTOM_DATA, CustomData.of(gt));
            pA.getInventory().add(m4);
            data.getLedger().grantCredits(PROBE_A_UUID, 500L);
            long treasPreRefill = data.getLedger().getTeamTreasuryCredits();

            var rf1 = ClassLoadoutAndRefillService.executeSmartRefill(pA);
            var rf2 = ClassLoadoutAndRefillService.executeSmartRefill(pA);
            boolean refillOk = rf1.ok() && rf1.creditsCharged() > 0 && rf1.ammoDelivered() == 150
                    && rf2.ok() && rf2.creditsCharged() == 0 && rf2.ammoDelivered() == 0
                    && data.getLedger().getTeamTreasuryCredits() == treasPreRefill;
            boolean ok = all6Ok && refillOk;
            checks.add(check("six_class_rigs_and_smart_refill_delta", ok,
                    "all6=" + all6Ok + (rigDetail.isEmpty() ? "" : " " + rigDetail) + " rf1Cost=" + rf1.creditsCharged() + " rf1Ammo=" + rf1.ammoDelivered() + " rf2Cost=" + rf2.creditsCharged()));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("six_class_rigs_and_smart_refill_delta", false, t.toString()));
            allPass = false;
        }

        // Check 9: Core-zero Dawn Rollback restores dawn companions, class_rig, and purges post-dawn hires
        try {
            if ("plains_part1".equals(stage)) {
                ClassLoadoutAndRefillService.switchClass(pA, "rifleman", true);
                int dawnDay = Math.max(1, data.getDayNumber());
                DawnStructureRestoreService.captureDawn(ow, data, dawnDay);
                int dawnCount = data.getCompanionStore().countAliveGlobal();
                // Switch class post-dawn & hire extra companion for pB
                ClassLoadoutAndRefillService.switchClass(pA, "heavy", true);
                data.getLedger().grantCredits(PROBE_B_UUID, 200L);
                var postHire = CompanionAiService.hireCompanion(pB, "rifleman");
                if (postHire.ok()) {
                    var pBList = data.getCompanionStore().listCompanionsByOwner(PROBE_B_UUID);
                    postDawnCompId = pBList.get(pBList.size() - 1).id;
                }
                int afterPostHire = data.getCompanionStore().countAliveGlobal();
                CompanionAndMerchantManager.restoreDawn(srv, ow, data, dawnDay);
                int afterRestore = data.getCompanionStore().countAliveGlobal();
                // FakePlayer pA is not in srv.getPlayerList().getPlayers(), so invoke the exact login/sync path
                ClassLoadoutAndRefillService.syncPlayerClass(pA, data);
                boolean classRestored = "rifleman".equals(ClassLoadoutAndRefillService.getCurrentClassId(pA))
                        && pA.getTags().contains("starfall_class_rifleman")
                        && !pA.getTags().contains("starfall_class_heavy")
                        && StarfallConfig.get().merchants().classRig("rifleman").rigItemId()
                                .equals(ClassLoadoutAndRefillService.readEquippedRigItemId(pA));

                // Regression R6 (HIGH-1): needsRespawn=true companion must be snapped back to dawn (x,y,z) by rebindOrRespawnLoadedFast
                boolean unloadedDawnOk = true;
                var pARestored = data.getCompanionStore().listCompanionsByOwner(PROBE_A_UUID);
                if (!pARestored.isEmpty()) {
                    var dr = pARestored.get(0);
                    Entity de = CompanionAiService.findEntity(ow, dr);
                    if (de != null) {
                        double dx = dr.x, dy = dr.y, dz = dr.z;
                        de.teleportTo(ow, dx + 6.0, dy, dz + 6.0, Set.of(), de.getYRot(), de.getXRot());
                        dr.needsRespawn = true;
                        CompanionAiService.rebindOrRespawnLoadedFast(ow, data);
                        unloadedDawnOk = !dr.needsRespawn && de.distanceToSqr(dx, dy, dz) < 1.0;
                    }
                }
                boolean ok = postHire.ok() && afterPostHire == dawnCount + 1 && afterRestore == dawnCount
                        && data.getCompanionStore().getCompanion(postDawnCompId) == null
                        && classRestored && unloadedDawnOk;
                checks.add(check("dawn_rollback_restores_companions_no_ghosts", ok,
                        "dawn=" + dawnCount + " post=" + afterPostHire + " restored=" + afterRestore
                                + " classRestored=" + classRestored + " unloadedDawnOk=" + unloadedDawnOk));
                allPass &= ok;
            } else {
                checks.add(check("dawn_rollback_restores_companions_no_ghosts", true, "skipped_non_plains_part1"));
            }
        } catch (Throwable t) {
            checks.add(check("dawn_rollback_restores_companions_no_ghosts", false, t.toString()));
            allPass = false;
        }

        // Check 10: Transfer + Medic rig revive speed + Vehicle fleet cap guard
        try {
            var pAList = data.getCompanionStore().listCompanionsByOwner(PROBE_A_UUID);
            var pBList = data.getCompanionStore().listCompanionsByOwner(PROBE_B_UUID);
            boolean transferOk = false;
            if (!pAList.isEmpty() && pBList.size() < 5) {
                String txId = pAList.get(pAList.size() - 1).id;
                var txRes = CompanionAiService.transferCompanion(pA, txId, pB);
                var backRes = CompanionAiService.transferCompanion(pB, txId, pA);
                transferOk = txRes.ok() && backRes.ok();
            }
            ClassLoadoutAndRefillService.switchClass(pA, "medic", true);
            float medMult = ClassLoadoutAndRefillService.getReviveSpeedMultiplier(pA);
            ClassLoadoutAndRefillService.switchClass(pA, "rifleman", true);
            boolean medMultOk = medMult >= 1.5f;

            // R1 #1, #2, #3, #5, #14 regressions:
            // - Real SuperbWarfare ContainerBlockItem jet ban (BLOCK_ENTITY_DATA)
            // - Real purchase of veh_truck via vehicle_engineer (creates valid container stack!)
            // - Enemy turret tag is NOT friendly
            // - AT rocket AmmoHitBlockEvent splash hits hostile & leaves friendly/blocks unharmed
            // - Full-HP medbay heal charges 0
            boolean bannedOk = com.starfall.bastion.core.RulePredicates.isPlayerItemBlocked(
                    "superbwarfare:a_10a", StarfallConfig.get().recipeFilters());
            EntityType<?> jetType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:a_10a")).orElse(null);
            if (jetType == null) {
                bannedOk = false;
            } else {
                ItemStack realJetCont = com.atsuishio.superbwarfare.item.container.ContainerBlockItem.createInstance(jetType);
                bannedOk &= BaseMerchantService.isContainerVehicleBanned(realJetCont);
            }
            data.getLedger().grantCredits(PROBE_A_UUID, 400L);
            Item alloyForVeh = BuiltInRegistries.ITEM.get(ResourceLocation.parse("starfall_bastion:refined_alloy_ingot"));
            pA.getInventory().add(new ItemStack(alloyForVeh, 6));
            var vehBuyRes = BaseMerchantService.executeBuy(pA, "vehicle_engineer", "veh_truck");

            // Regression R3 (HIGH-2): Fleet cap rejection check (fill fake fleet entries to cap, verify rejection, then clean up!)
            int fleetCap = PlayerFleetService.getTeamFleetCap(data);
            List<UUID> tempFleetIds = new ArrayList<>();
            while (data.getLogisticsStore().countFleetVehicles() < fleetCap) {
                UUID fu = UUID.randomUUID();
                LogisticsStore.PlayerFleetVehicleRecord fv = new LogisticsStore.PlayerFleetVehicleRecord(fu);
                fv.entityType = "superbwarfare:truck";
                data.getLogisticsStore().putFleetVehicle(fv);
                tempFleetIds.add(fu);
            }
            data.getLedger().grantCredits(PROBE_A_UUID, 400L);
            pA.getInventory().add(new ItemStack(alloyForVeh, 6));
            var fleetCapFail = BaseMerchantService.executeBuy(pA, "vehicle_engineer", "veh_truck");
            boolean fleetCapBlocked = !fleetCapFail.ok();
            for (UUID fu : tempFleetIds) {
                data.getLogisticsStore().removeFleetVehicle(fu);
            }

            // R2 & R3 regressions: non-Enemy mobs tagged starfall_enemy_turret / starfall_enemy_vehicle
            // MUST be treated as hostile and NOT friendly, AT splash must be spherical (cube corner spared!),
            // zero block break, and EntityKillByGunEvent with real AT Mob attacker MUST trigger AT splash.
            Cow fakeEnemyTurret = EntityType.COW.create(ow);
            Cow fakeEnemyVehicle = EntityType.COW.create(ow);
            Cow cubeCornerMob = EntityType.COW.create(ow);
            boolean enemyTurretNotFriendly = true;
            boolean atSplashOk = true;
            boolean sphereOnlyOk = true;
            boolean killEventSplashOk = true;
            boolean zeroBlockBreakOk = true;
            LivingEntity atAttacker = pA;
            for (CompanionAndMerchantStore.CompanionRecord cr : pAList) {
                if ("at".equals(cr.roleId)) {
                    Entity ae = CompanionAiService.findEntity(ow, cr);
                    if (ae instanceof LivingEntity le) atAttacker = le;
                }
            }
            if (fakeEnemyTurret != null) {
                fakeEnemyTurret.addTag("starfall_enemy_turret");
                enemyTurretNotFriendly = !CompanionAiService.isFriendlyEntity(fakeEnemyTurret)
                        && CompanionAiService.isHostileTarget(fakeEnemyTurret);

                double sx = pA.getX() + 25.0, sy = pA.getY(), sz = pA.getZ();
                BlockPos stonePos = BlockPos.containing(sx, sy - 1, sz);
                var blockBefore = ow.getBlockState(stonePos);
                // AT splash regression via direct triggerSafeAtRocketSplash
                fakeEnemyTurret.moveTo(sx, sy, sz, 0.0f, 0.0f);
                fakeEnemyTurret.setHealth(fakeEnemyTurret.getMaxHealth());
                ow.addFreshEntity(fakeEnemyTurret);
                if (cubeCornerMob != null) {
                    cubeCornerMob.addTag("starfall_enemy_turret");
                    // Corner offset (4.0, 4.0, 4.0) => dist ~6.93 > 4.5 (inside cube AABB, OUTSIDE sphere!)
                    cubeCornerMob.moveTo(sx + 4.0, sy + 4.0, sz + 4.0, 0.0f, 0.0f);
                    cubeCornerMob.setHealth(cubeCornerMob.getMaxHealth());
                    ow.addFreshEntity(cubeCornerMob);
                }
                float hpBefore = fakeEnemyTurret.getHealth();
                float cornerHpBefore = cubeCornerMob != null ? cubeCornerMob.getHealth() : 0f;
                float pAHpBefore = pA.getHealth();
                EntityKineticBullet rocket = new EntityKineticBullet(EntityKineticBullet.TYPE, ow);
                rocket.addTag(CompanionAiService.TAG_FRIENDLY_PROJ);
                rocket.addTag(CompanionAiService.TAG_AT_ROCKET);
                rocket.addTag(CompanionAiService.TAG_AT_SPLASH_RADIUS + "4.50");
                rocket.addTag(CompanionAiService.TAG_AT_SPLASH_DMG + "10.00");
                ow.addFreshEntity(rocket);
                CompanionAiService.triggerSafeAtRocketSplash(ow, rocket, sx, sy, sz);
                atSplashOk = fakeEnemyTurret.getHealth() < hpBefore && pA.getHealth() == pAHpBefore;
                sphereOnlyOk = cubeCornerMob == null || cubeCornerMob.getHealth() == cornerHpBefore;
                zeroBlockBreakOk = ow.getBlockState(stonePos).equals(blockBefore);
                rocket.discard();
                if (cubeCornerMob != null) cubeCornerMob.discard();

                // EntityKillByGunEvent regression via real event bus dispatch with AT Mob attacker
                if (fakeEnemyVehicle != null) {
                    fakeEnemyVehicle.addTag("starfall_enemy_vehicle");
                    enemyTurretNotFriendly &= !CompanionAiService.isFriendlyEntity(fakeEnemyVehicle)
                            && CompanionAiService.isHostileTarget(fakeEnemyVehicle);
                    fakeEnemyVehicle.moveTo(pA.getX() + 26.0, pA.getY(), pA.getZ(), 0.0f, 0.0f);
                    fakeEnemyVehicle.setHealth(fakeEnemyVehicle.getMaxHealth());
                    ow.addFreshEntity(fakeEnemyVehicle);
                    float vHpBefore = fakeEnemyVehicle.getHealth();
                    EntityKineticBullet killRocket = new EntityKineticBullet(EntityKineticBullet.TYPE, ow);
                    killRocket.addTag(CompanionAiService.TAG_FRIENDLY_PROJ);
                    killRocket.addTag(CompanionAiService.TAG_AT_ROCKET);
                    killRocket.addTag(CompanionAiService.TAG_AT_SPLASH_RADIUS + "4.50");
                    killRocket.addTag(CompanionAiService.TAG_AT_SPLASH_DMG + "6.00");
                    ow.addFreshEntity(killRocket);
                    EntityKillByGunEvent killEvt = new EntityKillByGunEvent(
                            killRocket, fakeEnemyTurret, atAttacker,
                            ResourceLocation.parse("tacz:rpg7"), ResourceLocation.parse("tacz:rpg7_default"),
                            10.0f, Pair.of(ow.damageSources().generic(), ow.damageSources().generic()),
                            false, 1.0f, LogicalSide.SERVER
                    );
                    NeoForge.EVENT_BUS.post(killEvt);
                    killEventSplashOk = fakeEnemyVehicle.getHealth() < vHpBefore && pA.getHealth() == pAHpBefore;
                    killRocket.discard();

                    // Regression R4 (HIGH-1): Real non-LivingEntity SuperbWarfare VehicleEntity direct AT hit via EntityHurtByGunEvent.Pre!
                    EntityType<?> truckType = BuiltInRegistries.ENTITY_TYPE.getOptional(ResourceLocation.parse("superbwarfare:truck")).orElse(null);
                    if (truckType != null) {
                        Entity realEnemyVeh = truckType.create(ow);
                        if (realEnemyVeh != null) {
                            realEnemyVeh.addTag("starfall_enemy_vehicle");
                            realEnemyVeh.moveTo(pA.getX() + 26.5, pA.getY(), pA.getZ(), 0.0f, 0.0f);
                            ow.addFreshEntity(realEnemyVeh);
                            float truckHpBefore = realEnemyVeh instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity ve ? ve.getHealth() : -1.0f;
                            fakeEnemyVehicle.invulnerableTime = 0;
                            fakeEnemyVehicle.setHealth(fakeEnemyVehicle.getMaxHealth());
                            float vehSplashHpBefore = fakeEnemyVehicle.getHealth();
                            EntityKineticBullet vehRocket = new EntityKineticBullet(EntityKineticBullet.TYPE, ow);
                            vehRocket.setOwner(atAttacker);
                            vehRocket.addTag(CompanionAiService.TAG_FRIENDLY_PROJ);
                            vehRocket.addTag(CompanionAiService.TAG_AT_ROCKET);
                            vehRocket.addTag(CompanionAiService.TAG_AT_SPLASH_RADIUS + "4.50");
                            vehRocket.addTag(CompanionAiService.TAG_AT_SPLASH_DMG + "6.00");
                            ow.addFreshEntity(vehRocket);
                            EntityHurtByGunEvent.Pre vehPre = new EntityHurtByGunEvent.Pre(
                                    vehRocket, realEnemyVeh, atAttacker,
                                    ResourceLocation.parse("tacz:rpg7"), ResourceLocation.parse("tacz:rpg7_default"),
                                    30.0f, Pair.of(ow.damageSources().generic(), ow.damageSources().generic()),
                                    false, 1.0f, LogicalSide.SERVER
                            );
                            NeoForge.EVENT_BUS.post(vehPre);
                            boolean truckDamaged = !(realEnemyVeh instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity veAfter)
                                    || veAfter.getHealth() < truckHpBefore;
                            killEventSplashOk &= fakeEnemyVehicle.getHealth() < vehSplashHpBefore
                                    && truckDamaged
                                    && pA.getHealth() == pAHpBefore;
                            vehRocket.discard();
                            realEnemyVeh.discard();
                        } else {
                            killEventSplashOk = false;
                        }
                    } else {
                        killEventSplashOk = false;
                    }
                    fakeEnemyVehicle.discard();
                } else {
                    enemyTurretNotFriendly = false;
                    killEventSplashOk = false;
                }
                fakeEnemyTurret.discard();
            } else {
                enemyTurretNotFriendly = false;
                atSplashOk = false;
                killEventSplashOk = false;
            }

            pA.setHealth(pA.getMaxHealth());
            pA.getFoodData().setFoodLevel(20);
            pA.removeAllEffects();
            long preHealBal = data.getLedger().getCredits(PROBE_A_UUID);
            var noopHeal = BaseMerchantService.executeMedbayHeal(pA);
            boolean healNoopOk = noopHeal.ok() && data.getLedger().getCredits(PROBE_A_UUID) == preHealBal;

            boolean ok = transferOk && medMultOk && bannedOk && vehBuyRes.ok() && fleetCapBlocked
                    && enemyTurretNotFriendly && atSplashOk && sphereOnlyOk && zeroBlockBreakOk
                    && killEventSplashOk && healNoopOk;
            checks.add(check("transfer_medic_mult_and_banned_jet_guard", ok,
                    "transfer=" + transferOk + " medMult=" + medMult + " bannedJet=" + bannedOk
                            + " vehBuy=" + vehBuyRes.ok() + " fleetCap=" + fleetCapBlocked
                            + " enemyTurret=" + enemyTurretNotFriendly + " atSplash=" + atSplashOk
                            + " sphereOnly=" + sphereOnlyOk + " noBlockBreak=" + zeroBlockBreakOk
                            + " killSplash=" + killEventSplashOk + " healNoop=" + healNoopOk));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("transfer_medic_mult_and_banned_jet_guard", false, t.toString()));
            allPass = false;
        }

        // Check 11: Real COMBAT tick budget < 3ms measured over 20 steady-state ticks WITH live hostile target + flying TaCZ bullets!
        Zombie liveTarget = EntityType.ZOMBIE.create(ow);
        float liveTargetHp = 0.0f;
        if (liveTarget != null) {
            liveTarget.moveTo(pA.getX() + 10.0, pA.getY(), pA.getZ(), 0.0f, 0.0f);
            liveTarget.setNoAi(true);
            var maxHpAttr = liveTarget.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH);
            if (maxHpAttr != null) maxHpAttr.setBaseValue(200.0);
            liveTarget.setHealth(200.0f);
            liveTargetHp = 200.0f;
            ow.addFreshEntity(liveTarget);
            // Fire an initial real flying bullet from a companion toward liveTarget so live projectile hit is guaranteed within 20 ticks
            List<CompanionAndMerchantStore.CompanionRecord> squad = data.getCompanionStore().listCompanionsByOwner(PROBE_A_UUID);
            CompanionConfig cCfg = StarfallConfig.get().companions();
            for (CompanionAndMerchantStore.CompanionRecord cr : squad) {
                Entity ce = CompanionAiService.findEntity(ow, cr);
                CompanionConfig.RoleDef role = cCfg.role(cr.roleId);
                if (ce instanceof Mob mob && role != null) {
                    CompanionAiService.fireTaCZBullet(ow, mob, liveTarget, role);
                }
            }
        }
        data.setDirty();
        pendingBudget = new PendingBudgetCheck(src, stage, allPass, checks, liveTarget, liveTargetHp);
    }

    private static void runRestartVerify(CommandSourceStack src, MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;
        try {
            BaseMerchantService.ensureAllMerchants(ow, data);
            CompanionAiService.rebindOrRespawnLoaded(ow, data);

            int merchantEntities = 0;
            int companionEntities = 0;
            for (Entity e : ow.getAllEntities()) {
                if (BaseMerchantService.isMerchantEntity(e) && e.isAlive()) merchantEntities++;
                if (CompanionAiService.isCompanionEntity(e) && e.isAlive()) companionEntities++;
            }
            int storeComp = data.getCompanionStore().countAliveGlobal();
            int storeMerch = data.getCompanionStore().allMerchants().size();
            boolean ok = storeMerch == 5 && merchantEntities == 5 && storeComp >= 5 && companionEntities == storeComp;
            checks.add(check("cold_restart_no_dup_merchants_or_companions", ok,
                    "storeMerch=" + storeMerch + " liveMerch=" + merchantEntities
                            + " storeComp=" + storeComp + " liveComp=" + companionEntities));
            allPass &= ok;
        } catch (Throwable t) {
            checks.add(check("cold_restart_no_dup_merchants_or_companions", false, t.toString()));
            allPass = false;
        } finally {
            SiteAnchor hq = data.getHqAnchor();
            if (hq != null) {
                ChunkPos cp = new ChunkPos(hq.x() >> 4, hq.z() >> 4);
                ow.getChunkSource().removeRegionTicket(TicketType.FORCED, cp, 8, cp);
                for (CompanionAndMerchantStore.MerchantRecord m : data.getCompanionStore().allMerchants()) {
                    ChunkPos mcp = new ChunkPos(((int) Math.floor(m.anchorX)) >> 4, ((int) Math.floor(m.anchorZ)) >> 4);
                    ow.getChunkSource().removeRegionTicket(TicketType.FORCED, mcp, 2, mcp);
                }
            }
        }
        writeAndEmit(src, "plains_part2_restart", allPass, checks);
    }

    private static Map<String, Object> check(String name, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("ok", ok);
        m.put("detail", detail);
        return m;
    }

    private static void writeAndEmit(CommandSourceStack src, String stage, boolean allPass, List<Map<String, Object>> checks) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("stage", stage);
        report.put("allPass", allPass);
        report.put("checks", checks);
        try {
            Path out = Path.of("phase5_world_report_" + stage + ".json");
            Files.writeString(out, GSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (Exception ex) {
            LOGGER.warn("Failed writing phase5 report: {}", ex.toString());
        }
        String tag = allPass ? "[SELFTEST_PASS]" : "[SELFTEST_FAIL]";
        LOGGER.info("{} Phase5 stage={} checks={}", tag, stage, checks);
        src.sendSuccess(() -> net.minecraft.network.chat.Component.literal(tag + " Phase5 " + stage), false);
    }
}
