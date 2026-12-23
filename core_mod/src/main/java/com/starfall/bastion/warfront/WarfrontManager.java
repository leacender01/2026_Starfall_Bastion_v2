package com.starfall.bastion.warfront;

import com.starfall.bastion.building.DawnDiffCodec;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.BaseMerchantService;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.defense.MffsAllyFilter;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import com.tacz.guns.api.event.common.EntityHurtByGunEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityMountEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.ExplosionEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Phase 6 lifecycle coordinator, event guards, command handlers,
 * and core_zero dawn rollback (`day_<N>_phase6.bin`).
 */
public final class WarfrontManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallPhase6");
    private static int tickCounter = 0;
    private static volatile double lastTickMs = 0.0;

    private WarfrontManager() {}

    public static double getLastTickMs() {
        return lastTickMs;
    }

    public static void onServerStarted(ServerStartedEvent event) {
        tickCounter = 0;
        WarfrontSquadAiService.registerCallbacks();
        WarfrontSquadAiService.resetRuntime();
        WeatherAndBloodMoonService.resetRuntime();
        OutpostContestAndContractService.resetRuntime();
        ServerLevel ow = event.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs != null && hqs.hqBuildComplete()) {
            OutpostContestAndContractService.syncOutpostsFromRegistry(data);
            if (data.getPhase() != CampaignPhase.STAGING && data.getPendingDawnRestoreDay() <= 0) {
                OutpostContestAndContractService.retrofitMismatchedOutpostBlueprintsInWorld(event.getServer(), ow, data);
                OutpostContestAndContractService.applyOutpostOwnersToRegistry(data);
            }
        }
    }

    public static void onServerStopping(ServerStoppingEvent event) {
        WarfrontSquadAiService.resetRuntime();
        WeatherAndBloodMoonService.resetRuntime();
        OutpostContestAndContractService.resetRuntime();
    }

    public static void onConfigReloaded(MinecraftServer srv) {
        if (srv == null) return;
        CampaignSavedData data = CampaignSavedData.get(srv.overworld());
        if (data.getPendingDawnRestoreDay() > 0) return;
        OutpostContestAndContractService.syncOutpostsFromRegistry(data);
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING || data.getPhase() == CampaignPhase.READY || data.getPendingDawnRestoreDay() > 0) return;

        StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) return;

        tickCounter++;
        long t0 = System.nanoTime();
        boolean paused = (data.getPhase() == CampaignPhase.PAUSED);

        if (tickCounter % 200 == 1) {
            OutpostContestAndContractService.syncOutpostsFromRegistry(data);
        }
        if (!paused) {
            WeatherAndBloodMoonService.tick(srv, ow, data, 1);
            OutpostContestAndContractService.tick(srv, ow, data, 1);
        }
        WarfrontSquadAiService.tick(srv, ow, data, tickCounter, paused);

        lastTickMs = (System.nanoTime() - t0) / 1_000_000.0;
        if (lastTickMs > 2.8) {
            LOGGER.warn("[StarfallPhase6] Slow tick #{} total={}ms", tickCounter, String.format(Locale.ROOT, "%.3f", lastTickMs));
        }
    }

    // --- Event Guards ---

    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (!(event.getLevel() instanceof ServerLevel ow) || ow != ow.getServer().overworld()) return;
        Entity e = event.getEntity();
        CampaignSavedData data = CampaignSavedData.get(ow);
        WarfrontStore ws = data.getWarfrontStore();
        if (ws.consumePendingDiscardUuid(e.getUUID().toString())) {
            e.discard();
            event.setCanceled(true);
            data.setDirty();
            return;
        }
        if (e.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER)) {
            if (e.getTags().contains(WarfrontSquadAiService.TAG_WF_SPAWNING)) return;
            Entity veh = e.getVehicle();
            String uid = WarfrontSquadAiService.extractUnitId(e);
            WarfrontStore.SquadUnitRecord rec = uid != null ? ws.getUnit(uid) : null;
            boolean validOwner = veh != null && veh.isAlive() && WarfrontSquadAiService.isWarfrontEntity(veh)
                    && rec != null && rec.alive && rec.isVehicle
                    && (rec.entityUuid.isBlank() || rec.entityUuid.equalsIgnoreCase(veh.getUUID().toString()));
            if (!validOwner) {
                e.discard();
                event.setCanceled(true);
                return;
            }
            if (e instanceof net.minecraft.world.entity.Mob dMob) {
                com.starfall.bastion.companion.NpcCombatNormalizer.applyImmortalService(dMob);
            }
            return;
        }
        if (!WarfrontSquadAiService.isWarfrontEntity(e)) return;
        if (e.getTags().contains(WarfrontSquadAiService.TAG_WF_SPAWNING)) return;
        String uid = WarfrontSquadAiService.extractUnitId(e);
        WarfrontStore.SquadUnitRecord rec = uid != null ? ws.getUnit(uid) : null;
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
        rec.virtualized = false;
        if (rec.isVehicle) {
            e.setNoGravity(true);
            if (e instanceof ConvoyVehicleAccess acc) {
                acc.starfall$setWarfrontControlled(true);
            }
            WarfrontSquadAiService.registerVehicleBinding(e.getUUID(), rec.id);
        } else if (e instanceof net.minecraft.world.entity.Mob mob) {
            com.starfall.bastion.companion.NpcCombatNormalizer.applyCombatSoldier(mob);
        }
        if (rec.faction == WarfrontStore.Faction.FRIENDLY) CompanionAiService.assignAllyTeam(ow, e);
        else WarfrontSquadAiService.assignEnemyTeam(ow, e);
    }

    public static void onEntityInteractSpecific(PlayerInteractEvent.EntityInteractSpecific event) {
        Entity target = event.getTarget();
        if (!WarfrontSquadAiService.isWarfrontEntity(target)
                && (target == null || !target.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER))) return;
        // Block EasyNPC GUI and enemy vehicle boarding
        event.setCancellationResult(InteractionResult.CONSUME);
        event.setCanceled(true);
    }

    public static void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        Entity target = event.getTarget();
        if (!WarfrontSquadAiService.isWarfrontEntity(target)
                && (target == null || !target.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER))) return;
        event.setCancellationResult(InteractionResult.CONSUME);
        event.setCanceled(true);
    }

    public static void onEntityMount(EntityMountEvent event) {
        if (!event.isMounting()) return;
        Entity mounted = event.getEntityBeingMounted();
        if (mounted != null && event.getEntityMounting() instanceof Player) {
            if (mounted.getTags().contains(WarfrontSquadAiService.TAG_ENEMY_VEHICLE)
                    || mounted.getTags().contains(WarfrontSquadAiService.TAG_WF_VEHICLE)
                    || (mounted instanceof ConvoyVehicleAccess acc && acc.starfall$isWarfrontControlled())) {
                event.setCanceled(true);
            }
        }
    }

    public static void onAttackEntity(AttackEntityEvent event) {
        Entity target = event.getTarget();
        if (target != null && target.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY)
                && event.getEntity() instanceof Player) {
            event.setCanceled(true);
        }
    }

    public static void onLivingDamagePre(LivingDamageEvent.Pre event) {
        Entity victim = unwrapPartEntity(event.getEntity());
        Entity direct = event.getSource().getDirectEntity();
        Entity attacker = event.getSource().getEntity();
        if (victim != null && victim.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER)) {
            event.setNewDamage(0.0f);
            return;
        }
        if (victim != null && WarfrontSquadAiService.isMountedInIntactShuttle(victim)) {
            event.setNewDamage(0.0f);
            return;
        }
        boolean fromEnemyProj = (direct != null && direct.getTags().contains("starfall_enemy_proj"));
        if (fromEnemyProj && MffsAllyFilter.isExplicitEnemy(victim)) {
            event.setNewDamage(0.0f);
            return;
        }
        boolean fromFriendlyProj = (direct != null && direct.getTags().contains(CompanionAiService.TAG_FRIENDLY_PROJ))
                || (direct instanceof Projectile dp && CompanionAiService.isFriendlyEntity(dp.getOwner()));
        boolean fromFriendly = fromFriendlyProj
                || attacker instanceof Player
                || CompanionAiService.isFriendlyEntity(attacker)
                || (attacker != null && attacker.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY));
        boolean victimFriendly = CompanionAiService.isFriendlyEntity(victim)
                || (victim != null && (victim.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY)
                || victim.getTags().contains("starfall_friendly_vehicle")));
        if (fromFriendly && victimFriendly && !(victim instanceof Player)) {
            event.setNewDamage(0.0f);
        } else if (fromFriendlyProj && victim instanceof Player) {
            event.setNewDamage(0.0f);
        }
    }

    private static Entity unwrapPartEntity(Entity e) {
        while (e instanceof net.neoforged.neoforge.entity.PartEntity<?> pe && pe.getParent() != null) {
            e = pe.getParent();
        }
        return e;
    }

    public static void onEntityHurtByGunPre(EntityHurtByGunEvent.Pre event) {
        Entity bullet = event.getBullet();
        Entity attacker = event.getAttacker();
        Entity hurt = unwrapPartEntity(event.getHurtEntity());
        if (hurt != null && (hurt.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER)
                || WarfrontSquadAiService.isMountedInIntactShuttle(hurt))) {
            event.setBaseAmount(0.0f);
            event.setCanceled(true);
            return;
        }
        if (bullet != null && bullet.getTags().contains("starfall_enemy_proj") && MffsAllyFilter.isExplicitEnemy(hurt)) {
            event.setBaseAmount(0.0f);
            event.setCanceled(true);
            return;
        }
        boolean fromFriendlyProj = (bullet != null && bullet.getTags().contains(CompanionAiService.TAG_FRIENDLY_PROJ));
        boolean fromFriendly = fromFriendlyProj
                || attacker instanceof Player
                || CompanionAiService.isFriendlyEntity(attacker)
                || (attacker != null && attacker.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY));
        boolean hurtWfFriendly = hurt != null && (hurt.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY)
                || hurt.getTags().contains("starfall_friendly_vehicle"));
        if (fromFriendly && hurtWfFriendly) {
            event.setBaseAmount(0.0f);
            event.setCanceled(true);
        }
    }

    public static void onLivingDrops(LivingDropsEvent event) {
        if (WarfrontSquadAiService.isWarfrontEntity(event.getEntity())) {
            event.getDrops().clear();
            event.setCanceled(true);
        }
    }

    public static void onLivingDeath(LivingDeathEvent event) {
        Entity e = event.getEntity();
        if (!WarfrontSquadAiService.isWarfrontEntity(e) || !(e.level() instanceof ServerLevel ow)) return;
        String uid = WarfrontSquadAiService.extractUnitId(e);
        if (uid == null) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord rec = ws.getUnit(uid);
        if (rec == null) return;

        rec.alive = false;
        WarfrontSquadAiService.cleanupUnitCaches(uid, rec.entityUuid);
        ws.removeUnit(uid);
        WarfrontSquadAiService.evictSquadCachesIfEmpty(ws, rec.squadId);
        if (rec.faction == WarfrontStore.Faction.ENEMY) {
            if (rec.isGarrison && !rec.laneKey.isBlank() && ws.countAliveGarrisonForOutpost(rec.laneKey) == 0) {
                WarfrontStore.OutpostWarState op = ws.getOutpost(rec.laneKey);
                if (op != null) {
                    op.garrisonCooldownUntilGameTime = ow.getGameTime() + 20L * 180L; // 3-min respawn cooldown
                }
            }
            WarfrontConfig.EnemyRoleDef rDef = StarfallConfig.get().warfront().enemyRole(rec.roleId);
            var diff = StarfallConfig.get().core().difficulties().get(data.getDifficulty().id());
            double credMult = diff != null ? diff.creditDropMult() : 1.0;
            long baseCred = Math.max(1L, Math.round((rDef != null ? rDef.creditsReward() : 6) * credMult));
            Entity killer = event.getSource().getEntity();
            if (killer instanceof ServerPlayer sp) {
                data.getLedger().grantCredits(sp.getUUID(), baseCred);
            } else {
                data.getLedger().grantTeamTreasuryCredits(baseCred);
            }
            if (rDef != null && ow.random.nextDouble() < rDef.techCoreChance()) {
                data.getLedger().grantTechCores(1L);
            }
            if (rec.isContractTarget) {
                OutpostContestAndContractService.onContractTargetKilled(ow.getServer(), ow, data);
            }
        }
        data.setDirty();
    }

    public static void onBlockBreak(BlockEvent.BreakEvent event) {
        if (!(event.getLevel() instanceof ServerLevel ow) || ow != ow.getServer().overworld()) return;
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (OutpostContestAndContractService.onJammerBlockBreak(ow, data, event.getPos())) {
            event.setCanceled(true);
        }
    }

    public static void onExplosionDetonate(ExplosionEvent.Detonate event) {
        if (!(event.getLevel() instanceof ServerLevel ow) || ow != ow.getServer().overworld()) return;

        // Zero friendly-fire filter for explosions affecting warfront units AND SuperbWarfare VehicleEntity!
        Entity indirect = event.getExplosion().getIndirectSourceEntity();
        Entity direct = event.getExplosion().getDirectSourceEntity();
        boolean fromEnemyProj = (direct != null && (direct.getTags().contains("starfall_enemy_proj")
                || MffsAllyFilter.isExplicitEnemy(direct)))
                || (indirect != null && MffsAllyFilter.isExplicitEnemy(indirect))
                || (direct instanceof Projectile ep && MffsAllyFilter.isExplicitEnemy(ep.getOwner()));
        boolean fromFriendlyProj = (direct != null && direct.getTags().contains(CompanionAiService.TAG_FRIENDLY_PROJ))
                || (direct instanceof Projectile dp && CompanionAiService.isFriendlyEntity(dp.getOwner()));
        boolean fromFriendly = fromFriendlyProj
                || indirect instanceof Player
                || direct instanceof Player
                || CompanionAiService.isFriendlyEntity(indirect)
                || CompanionAiService.isFriendlyEntity(direct)
                || (indirect != null && indirect.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY))
                || (direct != null && direct.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY));
        if (fromFriendly && !fromEnemyProj) {
            event.getAffectedEntities().removeIf(e -> {
                Entity u = unwrapPartEntity(e);
                if (u == null) return false;
                if (u instanceof Player) {
                    return fromFriendlyProj
                            || (indirect != null && indirect.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY))
                            || (direct != null && direct.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY));
                }
                return u.getTags().contains(WarfrontSquadAiService.TAG_WF_FRIENDLY)
                        || u.getTags().contains("starfall_friendly_vehicle")
                        || CompanionAiService.isFriendlyEntity(u);
            });
        } else if (fromEnemyProj) {
            event.getAffectedEntities().removeIf(e -> MffsAllyFilter.isExplicitEnemy(unwrapPartEntity(e)));
        }

        CampaignSavedData data = CampaignSavedData.get(ow);
        var cs = data.getWarfrontStore().getContract();
        if (!cs.active || !cs.jammerPlaced) return;
        for (net.minecraft.core.BlockPos bp : new java.util.ArrayList<>(event.getAffectedBlocks())) {
            if (OutpostContestAndContractService.onJammerBlockBreak(ow, data, bp)) {
                event.getAffectedBlocks().removeIf(p -> p.getX() == cs.jammerX && p.getZ() == cs.jammerZ
                        && (p.getY() == cs.jammerY || p.getY() == cs.jammerY + 1));
                break;
            }
        }
    }

    public static void onStructureGhostRepaired(ServerLevel ow, CampaignSavedData data, String structId) {
        WeatherAndBloodMoonService.onStructureGhostRepaired(ow, data, structId);
    }

    public static boolean handleWarfrontVehicleDestroyed(Entity e) {
        if (e == null || !WarfrontSquadAiService.isWarfrontEntity(e)) return false;
        if (!(e.level() instanceof ServerLevel ow)) return false;
        String uid = WarfrontSquadAiService.extractUnitId(e);
        if (uid == null) {
            discardMountedDrivers(e);
            e.discard();
            return true;
        }
        CampaignSavedData data = CampaignSavedData.get(ow);
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord rec = ws.getUnit(uid);
        if (rec != null && rec.alive) {
            boolean hasRiders = rec.isShuttleApc;
            if (!hasRiders) {
                for (WarfrontStore.SquadUnitRecord rider : ws.allUnits()) {
                    if (rider.alive && rec.id.equals(rider.ridingVehicleId)) {
                        hasRiders = true;
                        break;
                    }
                }
            }
            if (hasRiders) {
                WarfrontSquadAiService.dismountShuttlePassengers(ow, data, rec, true);
            }
            discardMountedDrivers(e);
            rec.alive = false;
            WarfrontSquadAiService.cleanupUnitCaches(uid, rec.entityUuid);
            ws.removeUnit(uid);
            WarfrontSquadAiService.evictSquadCachesIfEmpty(ws, rec.squadId);
            if (rec.faction == WarfrontStore.Faction.ENEMY) {
                var diff = StarfallConfig.get().core().difficulties().get(data.getDifficulty().id());
                double credMult = diff != null ? diff.creditDropMult() : 1.0;
                long reward = Math.max(15L, Math.round(35 * credMult));
                data.getLedger().grantTeamTreasuryCredits(reward);
                if (rec.isAirborne || rec.isBloodMoonUnit || ow.random.nextDouble() < 0.35) {
                    data.getLedger().grantTechCores(1L);
                }
                if (rec.isContractTarget) {
                    OutpostContestAndContractService.onContractTargetKilled(ow.getServer(), ow, data);
                }
            }
            data.setDirty();
        } else {
            discardMountedDrivers(e);
        }
        e.discard();
        return true;
    }

    private static void discardMountedDrivers(Entity veh) {
        for (Entity pass : new java.util.ArrayList<>(veh.getPassengers())) {
            if (pass.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER)) {
                pass.stopRiding();
                pass.discard();
            }
        }
    }

    // --- Player Commands Helpers ---

    public static CoreCampaignManager.ActionResult setSquadOrder(ServerLevel ow, CampaignSavedData data, String orderRaw, String targetOutpostId) {
        WarfrontStore ws = data.getWarfrontStore();
        String norm = orderRaw == null ? "" : orderRaw.trim().toLowerCase(Locale.ROOT);
        WarfrontStore.FriendlyGlobalOrder ord = switch (norm) {
            case "defend_hq", "hq", "defend" -> WarfrontStore.FriendlyGlobalOrder.DEFEND_HQ;
            case "hold_outposts", "hold", "outposts" -> WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS;
            case "assault", "push", "attack" -> WarfrontStore.FriendlyGlobalOrder.ASSAULT;
            case "rally", "retreat" -> WarfrontStore.FriendlyGlobalOrder.RALLY;
            default -> null;
        };
        if (ord == null) {
            return new CoreCampaignManager.ActionResult(false, "未知姿態：" + orderRaw + "（可用：defend_hq / hold_outposts / assault / rally）");
        }
        if (ord == WarfrontStore.FriendlyGlobalOrder.ASSAULT) {
            StructureRegistry.StructureEntry targetOp = targetOutpostId != null ? data.getStructureRegistry().get(targetOutpostId) : null;
            if (targetOp == null || (targetOp.kind() != StructureRegistry.StructureKind.OUTPOST_ENEMY
                    && targetOp.kind() != StructureRegistry.StructureKind.OUTPOST_FRIENDLY)) {
                return new CoreCampaignManager.ActionResult(false, "assault 必須指定有效的前哨 ID。");
            }
            ws.setAssaultTargetOutpostId(targetOutpostId);
        } else {
            ws.setAssaultTargetOutpostId("");
        }
        ws.setFriendlyOrder(ord);
        ws.setExplicitOrderSet(true);
        WarfrontSquadAiService.invalidateAllRoutes();
        String dropTarget = WarfrontSquadAiService.resolveFriendlyShuttleStagingTargetId(data, ws);
        String advTarget = WarfrontSquadAiService.resolveFriendlyInfantryAdvanceTargetId(data, ws, dropTarget);
        for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
            if (u.faction == WarfrontStore.Faction.FRIENDLY && !(u.isShuttleApc && u.shuttleReturning)) {
                boolean isOutboundShuttle = u.isShuttleApc && !u.shuttleReturning;
                boolean isMountedRider = u.ridingVehicleId != null && !u.ridingVehicleId.isBlank();
                if (isOutboundShuttle || isMountedRider) {
                    u.targetOutpostId = dropTarget;
                    u.patrolPeerOutpostId = ord == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS
                            || ord == WarfrontStore.FriendlyGlobalOrder.ASSAULT ? advTarget : "";
                    u.patrolReverse = false;
                } else {
                    u.targetOutpostId = advTarget;
                    u.patrolPeerOutpostId = "";
                    u.patrolReverse = false;
                }
            }
        }
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, "友軍兵營小隊姿態已切換為：" + ord.name()
                + (ord == WarfrontStore.FriendlyGlobalOrder.ASSAULT ? " -> " + ws.getAssaultTargetOutpostId() : ""));
    }

    public static CoreCampaignManager.ActionResult launchSpearhead(ServerLevel ow, CampaignSavedData data, String targetOutpostId) {
        WarfrontStore ws = data.getWarfrontStore();
        if (ws.getSpearheadChargeRatio() < 1.0) {
            return new CoreCampaignManager.ActionResult(false,
                    String.format(Locale.ROOT, "裝甲矛頭尚未充能完成（目前 %.0f%%）。", ws.getSpearheadChargeRatio() * 100.0));
        }
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry airpad = reg.findBySlot("airpad_radar");
        int tier = airpad != null ? airpad.tier() : 0;
        WarfrontDirectorLogic.SpearheadSpec spec = WarfrontDirectorLogic.resolveSpearheadSpec(tier);
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return new CoreCampaignManager.ActionResult(false, "基地尚未定位。");

        WarfrontConfig cfg = StarfallConfig.get().warfront();
        boolean needsVehicle = !spec.vehicleEntityId().isEmpty();
        boolean vehicleCapFull = needsVehicle
                && ws.countAliveSpearheadVehicles(WarfrontStore.Faction.FRIENDLY) >= cfg.maxActiveFriendlySpearheadVehicles();
        boolean infantryCapFull = ws.countAliveFriendlySquadInfantry() >= cfg.maxActiveFriendlySquadUnits();
        if (vehicleCapFull || (!needsVehicle && infantryCapFull)) {
            return new CoreCampaignManager.ActionResult(false, "友軍裝甲矛頭／兵營編制已達上限，請待現有單位戰損後再釋放（充能保留 100%）。");
        }

        double[] stage = SupplyConvoyManager.resolveSafeHqRoadStaging(data, airpad, hq.x() + 0.5, hq.y() + 1.0, hq.z() + 0.5, false);
        double sx = stage[0];
        double sy = stage[1];
        double sz = stage[2];
        String goal = (targetOutpostId != null && !targetOutpostId.isBlank()) ? targetOutpostId : "";
        if (goal.isBlank() && ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS) {
            String staging = WarfrontSquadAiService.resolveFriendlyShuttleStagingTargetId(data, ws);
            goal = WarfrontSquadAiService.resolveFriendlyInfantryAdvanceTargetId(data, ws, staging);
        }
        if (goal == null || goal.isBlank()) {
            goal = ws.getAssaultTargetOutpostId();
        }
        if (goal == null || goal.isBlank()) goal = "hq";

        String vehId = null;
        if (needsVehicle) {
            vehId = WarfrontSquadAiService.spawnFriendlySpearheadVehicle(ow, data, spec.vehicleEntityId(), sx, sy, sz, goal);
        }
        int spawnedEscort = WarfrontSquadAiService.spawnFriendlySquad(ow, data, spec.escortRoles(), sx + 3, sy, sz + 3, goal, true);
        if (vehId != null && spawnedEscort > 0) {
            WarfrontSquadAiService.mountSpearheadEscortsIntoVehicle(ow, data, vehId, goal);
        }
        if (vehId == null && spawnedEscort == 0) {
            return new CoreCampaignManager.ActionResult(false, "矛頭單位生成失敗（編制已滿或區塊未載入），已保留 100% 充能。");
        }
        ws.setSpearheadChargeRatio(0.0);
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true, String.format(
                "已釋放 %s（載具=%d、護衛步兵=%d，目標：%s）！",
                spec.label(), vehId != null ? 1 : 0, spawnedEscort, goal
        ));
    }

    public static CoreCampaignManager.ActionResult boostSpearhead(ServerPlayer sp, ServerLevel ow, CampaignSavedData data) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        if (ws.getSpearheadChargeRatio() >= 1.0) {
            return new CoreCampaignManager.ActionResult(false, "裝甲矛頭已滿充能，無需加速。");
        }
        long cost = cfg.spearheadBoostCreditsCost();
        int alloy = cfg.spearheadBoostAlloyCost();
        if (data.getLedger().getTeamTreasuryCredits() < cost) {
            return new CoreCampaignManager.ActionResult(false, "團隊金庫不足（加速充能需 " + cost + " 信用幣 + " + alloy + " 合金）。");
        }
        if (sp != null && alloy > 0 && BaseMerchantService.countRefinedAlloyIngots(sp) < alloy) {
            return new CoreCampaignManager.ActionResult(false, "背包精煉合金不足（需 " + alloy + " 錠）。");
        }
        data.getLedger().spendTeamTreasuryCredits(cost);
        if (sp != null && alloy > 0) BaseMerchantService.consumeRefinedAlloyIngots(sp, alloy);
        ws.setSpearheadChargeRatio(Math.min(1.0, ws.getSpearheadChargeRatio() + 0.50));
        data.setDirty();
        return new CoreCampaignManager.ActionResult(true,
                String.format(Locale.ROOT, "已消耗金庫 %d 幣 + 合金 %d 加速充能（目前 %.0f%%）。", cost, alloy, ws.getSpearheadChargeRatio() * 100.0));
    }

    // --- Dawn Snapshot Capture & Core-Zero Rollback ---

    public static void captureDawn(ServerLevel ow, CampaignSavedData data, int dayNumber) {
        try {
            int keepDays = StarfallConfig.get().core().dawnSnapshotKeepDays();
            DawnDiffCodec.writePhase6DayBytesAndPrune(
                    DawnStructureRestoreService.getDawnDir(ow.getServer()),
                    dayNumber,
                    data.getWarfrontStore().toCompressedBytes(),
                    keepDays
            );
        } catch (Exception ex) {
            LOGGER.warn("[StarfallPhase6] Failed capturing dawn snapshot: {}", ex.toString());
        }
    }

    public static void restoreDawn(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int dayNumber) {
        try {
            WarfrontStore cur = data.getWarfrontStore();
            // Discard ALL loaded warfront entities & queue unloaded ones so zero ghost units survive rollback!
            for (WarfrontStore.SquadUnitRecord u : cur.allUnitsSnapshot()) {
                WarfrontSquadAiService.discardUnitEntity(ow, cur, u);
            }
            for (Entity e : ow.getAllEntities()) {
                if (WarfrontSquadAiService.isWarfrontEntity(e) || e.getTags().contains(WarfrontSquadAiService.TAG_WF_DRIVER)) {
                    e.discard();
                }
            }
            OutpostContestAndContractService.cleanupContractEntitiesAndBlocks(ow, data);

            byte[] raw = DawnDiffCodec.readPhase6DayBytes(DawnStructureRestoreService.getDawnDir(srv), dayNumber);
            if (raw != null && raw.length > 0) {
                WarfrontStore dawn = new WarfrontStore();
                dawn.loadCompressedBytes(raw);
                for (String u : cur.snapshotPendingDiscardUuids()) {
                    dawn.addPendingDiscardUuid(u);
                }
                if (!cur.getContract().pendingJammerRestores.isEmpty()) {
                    dawn.getContract().pendingJammerRestores.addAll(cur.getContract().pendingJammerRestores);
                }
                if (dawn.getContract().active && dawn.getContract().jammerPlaced) {
                    dawn.getContract().jammerPlaced = false;
                    dawn.getContract().jammerPendingPlace = true;
                }
                for (WarfrontStore.SquadUnitRecord du : dawn.allUnits()) {
                    du.entityUuid = "";
                    du.virtualized = true;
                }
                cur.copyFrom(dawn);
            } else {
                // Clean reset of active units/weather/contract if day file absent
                for (WarfrontStore.SquadUnitRecord u : cur.allUnitsSnapshot()) cur.removeUnit(u.id);
                cur.getWeather().bloodMoonActive = false;
                cur.getWeather().activeWeather = "calm";
                cur.getWeather().weatherRemainingTicks = 0;
                cur.getContract().active = false;
                cur.getContract().contractType = "";
                cur.getContract().jammerPlaced = false;
                cur.getContract().jammerPendingPlace = false;
                for (WarfrontStore.OutpostWarState op : cur.allOutposts()) {
                    StructureRegistry.StructureEntry se = data.getStructureRegistry().get(op.outpostId);
                    if (se != null && se.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY) {
                        op.owner = WarfrontStore.Faction.FRIENDLY;
                    } else if (se != null && se.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                        op.owner = WarfrontStore.Faction.ENEMY;
                    }
                    op.contestProgress = 0.0;
                    op.disabled = false;
                    op.damagedBlockCount = 0;
                    op.integrityRatio = 1.0;
                    op.graceUntilGameTime = 0L;
                    op.garrisonCooldownUntilGameTime = 0L;
                }
                for (WarfrontStore.StructureIntegrityRecord hqi : cur.allHqIntegrities()) {
                    hqi.damagedBlockCount = 0;
                    hqi.integrityRatio = 1.0;
                    hqi.disabled = false;
                }
            }
            OutpostContestAndContractService.retrofitMismatchedOutpostBlueprintsInWorld(srv, ow, data);
            OutpostContestAndContractService.applyOutpostOwnersToRegistry(data);
            WeatherAndBloodMoonService.resetRuntime();
            WarfrontSquadAiService.resetRuntime();
            OutpostContestAndContractService.resetRuntime();
            data.setDirty();
        } catch (Exception ex) {
            LOGGER.warn("[StarfallPhase6] Failed restoring dawn snapshot: {}", ex.toString());
        }
    }
}
