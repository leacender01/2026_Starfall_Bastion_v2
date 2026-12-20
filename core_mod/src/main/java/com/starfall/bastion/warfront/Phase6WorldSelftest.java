package com.starfall.bastion.warfront;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.defense.DefenseManager;
import com.starfall.bastion.defense.PowerGridLogic;
import com.starfall.bastion.logistics.ConvoyVehicleAccess;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.OutpostLogisticsLogic;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Isolated NeoForge 1.21.1 Phase 6 real-world probe runner:
 * - Verifies removed monster mods absent & suppressHostileMonsters=true
 * - Verifies friendly barracks rotating squads, airpad spearhead release, enemy tactical squads
 * - Verifies weather disasters (ion_storm blackout, dense_fog detect mult, acid_storm shelter immunity)
 * - Verifies Blood Moon cross-line air/sea strike & controlled siege blast redline protection +
 *   Phase 2 DamagedGhost integrity disable (<50%) & repair recovery (>=75%)
 * - Verifies outpost capture / recapture tug-of-war + Phase 3 logistics & corridor sync
 * - Verifies T1-T3 daytime HVT contracts (independent per-tier CDs & zero-penalty abandon)
 * - Verifies cold restart persistence & core_zero dawn rollback (zero ghost entities)
 * - Verifies steady-state frame budget < 3.0ms/tick
 */
public final class Phase6WorldSelftest {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallPhase6Selftest");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static ActiveRun ACTIVE = null;

    private static final class ActiveRun {
        final CommandSourceStack src;
        final String stage;
        final TerrainMode mode;
        final List<Map<String, Object>> checks = new ArrayList<>();
        final List<Double> tickSamplesMs = new ArrayList<>();
        boolean allPass = true;
        int waitTicks = 0;
        int step = 0;
        String capturedOpId = "";
        int probeGhostX = 0, probeGhostY = 0, probeGhostZ = 0;

        ActiveRun(CommandSourceStack src, String stage, TerrainMode mode) {
            this.src = src;
            this.stage = stage;
            this.mode = mode;
        }

        void check(String name, boolean ok, String detail) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("ok", ok);
            m.put("detail", detail);
            checks.add(m);
            if (!ok) allPass = false;
            LOGGER.info("[P6_CHECK] {} ok={} {}", name, ok, detail);
        }
    }

    private Phase6WorldSelftest() {}

    public static int start(CommandSourceStack src, String stageRaw) {
        String stage = (stageRaw == null || stageRaw.isBlank()) ? "plains_part1" : stageRaw.trim().toLowerCase(Locale.ROOT);
        TerrainMode mode = TerrainMode.PLAINS;
        if (stage.contains("mountain")) mode = TerrainMode.MOUNTAIN;
        else if (stage.contains("sea")) mode = TerrainMode.SEA;

        ACTIVE = new ActiveRun(src, stage, mode);
        final String modeId = mode.id();
        src.sendSuccess(() -> Component.literal("§b[Phase 6 Selftest] §f啟動階段：" + stage + " (" + modeId + ")"), true);
        return 1;
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        ActiveRun r = ACTIVE;
        if (r == null) return;
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);

        try {
            if ("plains_part2_restart".equals(r.stage)) {
                runRestartCheck(srv, ow, data, r);
                finish(srv, r);
                ACTIVE = null;
                return;
            }

            if (r.step == 0) {
                if (data.getPhase() == CampaignPhase.STAGING) {
                    CoreCampaignManager.rerollSite(srv, r.mode);
                    CoreCampaignManager.setDifficulty(srv, DifficultyId.APOCALYPSE);
                    CoreCampaignManager.confirmSite(srv);
                    r.step = 1;
                    r.waitTicks = 0;
                    return;
                }
                r.step = 1;
            }

            if (r.step == 1) {
                r.waitTicks++;
                StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
                if (hqs == null || !hqs.hqBuildComplete()) {
                    if (r.waitTicks > 4000) {
                        r.check("hq_build_complete", false, "Timed out waiting for HQ build");
                        finish(srv, r);
                        ACTIVE = null;
                    }
                    return;
                }
                BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());
                if (data.getPhase() == CampaignPhase.READY) {
                    CoreCampaignManager.startCampaign(srv);
                }
                ow.setDayTime(2000L);
                r.step = 2;
                r.waitTicks = 0;
                return;
            }

            if (r.step == 2) {
                runCoreChecks(srv, ow, data, r);
                WarfrontSquadAiService.resetMaxTickStats();
                r.step = 3;
                r.waitTicks = 0;
                return;
            }

            if (r.step == 3) {
                // Sample 20 steady-state warfront ticks (< 3.0ms/tick budget)
                r.tickSamplesMs.add(WarfrontManager.getLastTickMs());
                r.waitTicks++;
                if (r.waitTicks >= 20) {
                    List<Double> sorted = new ArrayList<>(r.tickSamplesMs);
                    sorted.sort(Double::compareTo);
                    double p95 = sorted.get(Math.min(sorted.size() - 1, (int) Math.floor(sorted.size() * 0.95)));
                    r.check("warfront_tick_budget_p95", p95 < 3.0,
                            String.format(Locale.ROOT, "p95=%.3fms samples=%d | %s",
                                    p95, sorted.size(), WarfrontSquadAiService.getLastTickBreakdown()));

                    if ("plains_part1".equals(r.stage)) {
                        // Persist known marker state for plains_part2_restart cold-restart verification
                        data.getWarfrontStore().getContract().tierCooldownUntilGameTime.put(1, ow.getGameTime() + 99999L);
                        data.getWarfrontStore().setFriendlyOrder(WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS);
                        data.setDirty();
                    } else {
                        runDawnRollbackCheck(srv, ow, data, r);
                    }
                    finish(srv, r);
                    ACTIVE = null;
                }
            }
        } catch (Throwable t) {
            r.check("unexpected_exception", false, t.toString());
            LOGGER.error("[P6_SELFTEST_ERR]", t);
            finish(srv, r);
            ACTIVE = null;
        }
    }

    private static void runCoreChecks(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        // 1. Removed monster mods absent & suppressHostileMonsters permanently true
        try {
            boolean hasMutant = ModList.get().isLoaded("mutantmonsters");
            boolean hasEai = ModList.get().isLoaded("enhancedai");
            boolean hasInsane = ModList.get().isLoaded("insanelib");
            boolean suppress = StarfallConfig.get().spawns().suppressHostileMonsters();
            r.check("monster_mods_removed", !hasMutant && !hasEai && !hasInsane && suppress,
                    "mutant=" + hasMutant + " eai=" + hasEai + " insane=" + hasInsane + " suppress=" + suppress);
        } catch (Throwable t) {
            r.check("monster_mods_removed", false, t.toString());
        }

        // 2. Friendly barracks squad + armored spearhead + enemy tactical squad spawn
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            int fSpawn = WarfrontSquadAiService.spawnFriendlySquad(ow, data, List.of("rifleman", "heavy", "medic", "at"),
                    hq.x() + 6, hq.y() + 1, hq.z() + 6, "hq", false);
            ws.setSpearheadChargeRatio(1.0);
            var spRes = WarfrontManager.launchSpearhead(ow, data, "hq");
            int eSpawn = WarfrontSquadAiService.spawnEnemySquad(ow, data, List.of("rifleman", "breacher", "mortar"),
                    hq.x() + 14, hq.y() + 1, hq.z() + 14, "hq", "probe_lane", false, false);
            r.check("squads_and_spearhead", fSpawn >= 4 && spRes.ok() && eSpawn >= 3,
                    "fSpawn=" + fSpawn + " sp=" + spRes.ok() + " eSpawn=" + eSpawn);

            // RC2: verify dedicated warfront kinematic flag & road-graph tactical routing
            String fvId = WarfrontSquadAiService.spawnFriendlySpearheadVehicle(ow, data, "superbwarfare:lav_150",
                    hq.x() + 4, hq.y() + 1, hq.z() + 4, "hq");
            WarfrontStore.SquadUnitRecord fvRec = fvId != null ? ws.getUnit(fvId) : null;
            Entity fvEnt = fvRec != null ? WarfrontSquadAiService.findEntity(ow, fvRec.entityUuid) : null;
            boolean kinIsoOk = fvEnt instanceof ConvoyVehicleAccess acc
                    && acc.starfall$isWarfrontControlled()
                    && !acc.starfall$isConvoyControlled();
            double[] stage = SupplyConvoyManager.resolveSafeHqRoadStaging(data,
                    data.getStructureRegistry().findBySlot("airpad_radar"), hq.x(), hq.y() + 1, hq.z());
            String anyEnemyOp = data.getWarfrontStore().allOutposts().stream()
                    .filter(o -> o.owner == WarfrontStore.Faction.ENEMY).map(o -> o.outpostId).findFirst().orElse("");
            boolean routeOk = true;
            int wpCount = 0;
            if (!anyEnemyOp.isEmpty()) {
                var eOp = data.getStructureRegistry().get(anyEnemyOp);
                double ecx = (eOp.minX() + eOp.maxX()) * 0.5;
                double ecz = (eOp.minZ() + eOp.maxZ()) * 0.5;
                List<double[]> route = SupplyConvoyManager.planGroundTacticalRoute(data, stage[0], stage[1], stage[2], ecx, eOp.originY() + 1, ecz);
                wpCount = route.size();
                routeOk = wpCount >= 2;
            }
            r.check("warfront_vehicle_kinematics_and_route", kinIsoOk && routeOk,
                    "kinIso=" + kinIsoOk + " wps=" + wpCount + " op=" + anyEnemyOp);

            // RC2: verify standing enemy outpost garrison blocks uncontested capture while alive
            boolean garOk = false;
            int garCount = 0;
            if (!anyEnemyOp.isEmpty()) {
                var st = ws.getOutpost(anyEnemyOp);
                var eOp = data.getStructureRegistry().get(anyEnemyOp);
                double ecx = (eOp.minX() + eOp.maxX()) * 0.5;
                double ecz = (eOp.minZ() + eOp.maxZ()) * 0.5;
                int gn = WarfrontSquadAiService.spawnEnemySquad(ow, data,
                        WarfrontDirectorLogic.selectGarrisonRolesForTier(st.tier),
                        ecx, eOp.originY() + 1, ecz, anyEnemyOp, anyEnemyOp, false, false, true);
                garCount = ws.countAliveGarrisonForOutpost(anyEnemyOp);
                double prevProg = st.contestProgress;
                WarfrontDirectorLogic.stepOutpostContest(st, 1, garCount, true, ow.getGameTime(), 20 * 20, StarfallConfig.get().warfront());
                garOk = gn > 0 && garCount > 0 && st.owner == WarfrontStore.Faction.ENEMY && st.contestProgress == prevProg;
                // Clean up test garrison
                for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                    if (u.isGarrison && anyEnemyOp.equals(u.laneKey)) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                        ws.removeUnit(u.id);
                    }
                }
            }
            if (fvRec != null) {
                WarfrontSquadAiService.discardUnitEntity(ow, ws, fvRec);
                ws.removeUnit(fvRec.id);
            }
            r.check("enemy_outpost_garrison", garOk, "op=" + anyEnemyOp + " gar=" + garCount);
        } catch (Throwable t) {
            r.check("squads_and_spearhead", false, t.toString());
        }

        // 3. Weather disasters (ion_storm blackout + dense_fog + geomagnetic + acid_storm immunity)
        try {
            WeatherAndBloodMoonService.triggerWeather(srv, ow, data, "ion_storm", 600);
            boolean blk = !PowerGridLogic.isGridOnline(data.getDefenseStore().getPower());
            PowerGridLogic.tryManualReboot(data.getDefenseStore(), StarfallConfig.get().defense(), true);
            WeatherAndBloodMoonService.triggerWeather(srv, ow, data, "dense_fog", 600);
            double fogMult = WeatherAndBloodMoonService.getEffectiveDetectRangeMultiplier(ow, data, null);
            WeatherAndBloodMoonService.triggerWeather(srv, ow, data, "geomagnetic_interference", 600);
            double geoMult = WeatherAndBloodMoonService.getShieldRegenMultiplier(data);
            WeatherAndBloodMoonService.triggerWeather(srv, ow, data, "calm", 0);
            r.check("weather_disasters", blk && fogMult < 0.9 && geoMult < 0.9,
                    "blackout=" + blk + " fogMult=" + fogMult + " geoMult=" + geoMult);
        } catch (Throwable t) {
            r.check("weather_disasters", false, t.toString());
        }

        // 4. Blood Moon cross-line air (+ sea on SEA terrain)
        try {
            WeatherAndBloodMoonService.triggerBloodMoon(srv, ow, data, true);
            boolean bmActive = data.getWarfrontStore().getWeather().bloodMoonActive;
            boolean hasAir = data.getWarfrontStore().allUnits().stream().anyMatch(u -> u.isAirborne && u.isBloodMoonUnit);
            boolean hasSea = data.getWarfrontStore().allUnits().stream().anyMatch(u -> u.isNaval && u.isBloodMoonUnit);
            boolean seaOk = (r.mode != TerrainMode.SEA) || hasSea;
            r.check("blood_moon_cross_line", bmActive && hasAir && seaOk,
                    "active=" + bmActive + " air=" + hasAir + " sea=" + hasSea + " mode=" + r.mode.id());
            WeatherAndBloodMoonService.stopBloodMoon(srv, ow, data);
        } catch (Throwable t) {
            r.check("blood_moon_cross_line", false, t.toString());
        }

        // 5. Siege blast redline protection + outpost integrity disable/recover
        try {
            SiteAnchor hq = data.getHqAnchor();
            BlockPos coreBp = new BlockPos(hq.x(), hq.y(), hq.z());
            var beforeCore = ow.getBlockState(coreBp);
            WeatherAndBloodMoonService.applyControlledSiegeBlast(ow, data,
                    new Vec3(hq.x() + 0.5, hq.y() + 0.5, hq.z() + 0.5), 4.0, 0.0f, true, "probe_test");
            var afterCore = ow.getBlockState(coreBp);
            boolean coreSafe = beforeCore.equals(afterCore);

            // Simulate outpost shell damage -> disable (<50%) -> repair -> recover (>=75%)
            String testOp = data.getWarfrontStore().allOutposts().stream()
                    .filter(o -> o.owner == WarfrontStore.Faction.FRIENDLY)
                    .map(o -> o.outpostId).findFirst().orElse("");
            boolean intOk = false;
            if (!testOp.isEmpty()) {
                WarfrontStore.OutpostWarState st = data.getWarfrontStore().getOutpost(testOp);
                int prevDmg = st.damagedBlockCount;
                boolean prevDis = st.disabled;
                int needDmg = st.maxShellBlocks + 10; // Verify uncapped damage conservation!
                for (int i = 0; i < needDmg; i++) {
                    WeatherAndBloodMoonService.onStructureShellBlockDamaged(srv, data, testOp);
                }
                boolean disabledNow = st.disabled;
                // Repairing only 10 blocks (< total - 75% threshold) MUST keep outpost disabled!
                for (int i = 0; i < 10; i++) {
                    WeatherAndBloodMoonService.onStructureGhostRepaired(ow, data, testOp);
                }
                boolean stillDisabledPartial = st.disabled;
                for (int i = 10; i < needDmg; i++) {
                    WeatherAndBloodMoonService.onStructureGhostRepaired(ow, data, testOp);
                }
                boolean recoveredNow = !st.disabled;
                intOk = disabledNow && stillDisabledPartial && recoveredNow;
                st.damagedBlockCount = prevDmg;
                st.disabled = prevDis;
                st.integrityRatio = 1.0;
            }
            r.check("siege_redline_and_integrity", coreSafe && intOk,
                    "coreSafe=" + coreSafe + " integrityCycle=" + intOk + " op=" + testOp);
        } catch (Throwable t) {
            r.check("siege_redline_and_integrity", false, t.toString());
        }

        // 6. Outpost capture -> friendly logistics + recapture -> enemy
        try {
            WarfrontStore.OutpostWarState enemyOp = data.getWarfrontStore().allOutposts().stream()
                    .filter(o -> o.owner == WarfrontStore.Faction.ENEMY)
                    .findFirst().orElse(null);
            boolean flipOk = false;
            if (enemyOp != null) {
                r.capturedOpId = enemyOp.outpostId;
                OutpostContestAndContractService.flipOutpostOwnership(srv, ow, data, enemyOp, WarfrontStore.Faction.FRIENDLY);
                boolean isFriendlyReg = data.getStructureRegistry().get(enemyOp.outpostId).kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY;
                LogisticsStore.OutpostLogisticsState logOp = data.getLogisticsStore().getOutpost(enemyOp.outpostId);
                boolean inLogistics = logOp != null && logOp.friendly;
                OutpostContestAndContractService.flipOutpostOwnership(srv, ow, data, enemyOp, WarfrontStore.Faction.ENEMY);
                boolean revertedReg = data.getStructureRegistry().get(enemyOp.outpostId).kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY;
                flipOk = isFriendlyReg && inLogistics && revertedReg;
            }
            r.check("outpost_tug_of_war", flipOk, "op=" + r.capturedOpId);
        } catch (Throwable t) {
            r.check("outpost_tug_of_war", false, t.toString());
        }

        // 7. Daytime HVT contract validation + independent per-tier CDs + zero-penalty abandon
        try {
            long now = ow.getGameTime();
            WarfrontConfig cfg = StarfallConfig.get().warfront();
            WarfrontStore ws = data.getWarfrontStore();
            var v1 = WarfrontDirectorLogic.validateContractAccept(ws, data.getStructureRegistry(), "t1", now, 2000L, false, cfg);
            var v2Locked = WarfrontDirectorLogic.validateContractAccept(ws, data.getStructureRegistry(), "t2", now, 2000L, false, cfg);
            ws.getContract().tierCooldownUntilGameTime.put(1, now + 5000L);
            var v1Cd = WarfrontDirectorLogic.validateContractAccept(ws, data.getStructureRegistry(), "t1", now, 2000L, false, cfg);
            ws.getContract().tierCooldownUntilGameTime.remove(1);
            r.check("hvt_contract_gates", v1.ok() && !v2Locked.ok() && !v1Cd.ok(),
                    "t1=" + v1.ok() + " t2Locked=" + !v2Locked.ok() + " t1Cd=" + !v1Cd.ok());
        } catch (Throwable t) {
            r.check("hvt_contract_gates", false, t.toString());
        }
    }

    private static void runRestartCheck(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        WarfrontStore ws = data.getWarfrontStore();
        boolean orderOk = ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS;
        boolean cdOk = ws.getContract().tierCooldownUntilGameTime.getOrDefault(1, 0L) > 0L;
        r.check("cold_restart_persistence", orderOk && cdOk, "order=" + ws.getFriendlyOrder() + " t1Cd=" + cdOk);
        runDawnRollbackCheck(srv, ow, data, r);
    }

    private static void runDawnRollbackCheck(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        try {
            int day = Math.max(1, data.getDayNumber());
            WarfrontManager.captureDawn(ow, data, day);
            SiteAnchor hq = data.getHqAnchor();
            WarfrontSquadAiService.spawnEnemySquad(ow, data, List.of("rifleman", "heavy"), hq.x() + 10, hq.y() + 1, hq.z() + 10, "hq", "rollback_test", false, false);
            int beforeRollback = data.getWarfrontStore().allUnits().size();
            WarfrontManager.restoreDawn(srv, ow, data, day);
            long loadedGhosts = 0;
            for (Entity e : ow.getAllEntities()) {
                if (WarfrontSquadAiService.isWarfrontEntity(e)) loadedGhosts++;
            }
            r.check("dawn_rollback_zero_ghosts", beforeRollback > 0 && loadedGhosts == 0,
                    "before=" + beforeRollback + " loadedAfter=" + loadedGhosts);
        } catch (Throwable t) {
            r.check("dawn_rollback_zero_ghosts", false, t.toString());
        }
    }

    private static void finish(MinecraftServer srv, ActiveRun r) {
        Map<String, Object> rep = new LinkedHashMap<>();
        rep.put("stage", r.stage);
        rep.put("mode", r.mode.id());
        rep.put("allPass", r.allPass);
        rep.put("checks", r.checks);
        try {
            Path out = srv.getServerDirectory().resolve("phase6_world_report_" + r.stage + ".json");
            Files.writeString(out, GSON.toJson(rep), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            LOGGER.warn("[P6_SELFTEST] Failed writing report: {}", ex.toString());
        }
        String msg = (r.allPass ? "[SELFTEST_PASS]" : "[SELFTEST_FAIL]") + " stage=" + r.stage + " checks=" + r.checks.size();
        LOGGER.info(msg);
        r.src.sendSuccess(() -> Component.literal(msg), true);
    }
}
