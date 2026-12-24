package com.starfall.bastion.warfront;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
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
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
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
import java.util.UUID;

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
        String dmgShooterId = "";
        String dmgEnemyId = "";
        String dmgAllyId = "";
        float dmgEnemyStartHp = 0.0f;
        float dmgAllyStartHp = 0.0f;
        String sbFriendlyId = "";
        String sbEnemyId = "";
        float sbEnemyStartHp = 0.0f;
        float sbFriendlyStartHp = 0.0f;
        int sbGx = 0, sbGy = 0, sbGz = 0;
        boolean warmupChecked = false;
        int warmupSkirmishCd = 0;
        int warmupFriendlyOpCount = 0;
        int warmupGraceOkCount = 0;
        String rc8ApcId = "";
        String rc8ScoutId = "";
        String rc8OpId = "";
        List<String> rc8SquadIds = new ArrayList<>();
        double rc8OpCx = 0.0, rc8OpCz = 0.0;
        double rc8StartX = 0.0, rc8StartZ = 0.0;
        double rc8StartDistOp = 0.0;
        double rc8GoalDistOp = 0.0;
        double rc8MaxSpd = 0.0;
        boolean rc8Returned = false;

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
                    WarfrontStore wStart = data.getWarfrontStore();
                    long nowStart = ow.getGameTime();
                    r.warmupChecked = true;
                    r.warmupSkirmishCd = wStart.getDaytimeSkirmishCooldownTicks();
                    int fOps = 0;
                    int fGrace = 0;
                    for (WarfrontStore.OutpostWarState st : wStart.allOutposts()) {
                        if (st.owner == WarfrontStore.Faction.FRIENDLY) {
                            fOps++;
                            if (st.graceUntilGameTime > nowStart) fGrace++;
                        }
                    }
                    r.warmupFriendlyOpCount = fOps;
                    r.warmupGraceOkCount = fGrace;
                }
                ow.setDayTime(2000L);
                r.step = 2;
                r.waitTicks = 0;
                return;
            }

            if (r.step == 2) {
                runCoreChecks(srv, ow, data, r);
                setupRealGunfireTest(ow, data, r);
                r.step = 25;
                r.waitTicks = 0;
                return;
            }

            if (r.step == 25) {
                r.waitTicks++;
                if (r.waitTicks == 1 || r.waitTicks == 4 || r.waitTicks == 7) {
                    fireGunfireTestVolley(ow, data, r);
                }
                var ws = data.getWarfrontStore();
                WarfrontStore.SquadUnitRecord eRec = ws.getUnit(r.dmgEnemyId);
                boolean eDeadOrHurt = (eRec == null) || !eRec.alive;
                if (!eDeadOrHurt) {
                    net.minecraft.world.entity.Entity ee = WarfrontSquadAiService.findEntity(ow, eRec.entityUuid);
                    if (ee instanceof net.minecraft.world.entity.LivingEntity le && le.getHealth() < r.dmgEnemyStartHp - 0.5f) {
                        eDeadOrHurt = true;
                    }
                }
                if (eDeadOrHurt || r.waitTicks >= 35) {
                    finishGunfireTest(ow, data, r, eDeadOrHurt);
                    setupSandbagLosCombatTest(ow, data, r);
                    r.step = 26;
                    r.waitTicks = 0;
                }
                return;
            }

            if (r.step == 26) {
                r.waitTicks++;
                var ws = data.getWarfrontStore();
                WarfrontStore.SquadUnitRecord fe = ws.getUnit(r.sbFriendlyId);
                WarfrontStore.SquadUnitRecord ee = ws.getUnit(r.sbEnemyId);
                boolean eHurt = (ee == null) || !ee.alive;
                if (!eHurt) {
                    Entity ent = WarfrontSquadAiService.findEntity(ow, ee.entityUuid);
                    if (ent instanceof net.minecraft.world.entity.LivingEntity le && le.getHealth() < r.sbEnemyStartHp - 0.5f) {
                        eHurt = true;
                    }
                }
                boolean fHurt = (fe == null) || !fe.alive;
                if (!fHurt) {
                    Entity ent = WarfrontSquadAiService.findEntity(ow, fe.entityUuid);
                    if (ent instanceof net.minecraft.world.entity.LivingEntity le && le.getHealth() < r.sbFriendlyStartHp - 0.5f) {
                        fHurt = true;
                    }
                }
                if (eHurt || fHurt || r.waitTicks >= 80) {
                    finishSandbagLosCombatTest(ow, data, r, eHurt || fHurt, eHurt, fHurt);
                    setupRc8EnemyShuttleRetreatTest(ow, data, r);
                    r.step = 27;
                    r.waitTicks = 0;
                }
                return;
            }

            if (r.step == 27) {
                r.waitTicks++;
                var ws = data.getWarfrontStore();
                WarfrontStore.SquadUnitRecord apc = !r.rc8ApcId.isEmpty() ? ws.getUnit(r.rc8ApcId) : null;
                if (apc == null) {
                    finishRc8EnemyShuttleRetreatTest(ow, data, r, false);
                    WarfrontSquadAiService.resetMaxTickStats();
                    r.step = 3;
                    r.waitTicks = 0;
                    return;
                }
                WarfrontSquadAiService.tick(srv, ow, data, 1200 + r.waitTicks, false);
                if (!r.rc8Returned && apc.shuttleReturning) {
                    r.rc8Returned = true;
                    Vec3 rg = WarfrontSquadAiService.resolveEnemyShuttleOffscreenRetreatGoal(ow, data, apc);
                    r.rc8GoalDistOp = rg != null ? Math.hypot(rg.x - r.rc8OpCx, rg.z - r.rc8OpCz) : 0.0;
                    r.rc8StartX = apc.x;
                    r.rc8StartZ = apc.z;
                    r.rc8StartDistOp = Math.hypot(r.rc8StartX - r.rc8OpCx, r.rc8StartZ - r.rc8OpCz);
                }
                if (r.rc8Returned) {
                    r.rc8MaxSpd = Math.max(r.rc8MaxSpd, WarfrontSquadAiService.getGroundVehicleSpeed(apc.id));
                    double moved = Math.hypot(apc.x - r.rc8StartX, apc.z - r.rc8StartZ);
                    double endOp = Math.hypot(apc.x - r.rc8OpCx, apc.z - r.rc8OpCz);
                    if ((moved >= 3.0 && endOp >= r.rc8StartDistOp + 1.5) || !apc.alive) {
                        finishRc8EnemyShuttleRetreatTest(ow, data, r, true);
                        WarfrontSquadAiService.resetMaxTickStats();
                        r.step = 3;
                        r.waitTicks = 0;
                        return;
                    }
                }
                if (r.waitTicks >= 160) {
                    finishRc8EnemyShuttleRetreatTest(ow, data, r, false);
                    WarfrontSquadAiService.resetMaxTickStats();
                    r.step = 3;
                    r.waitTicks = 0;
                }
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
        // 1. Removed monster/hunger mods absent, suppressHostileMonsters=true, naturalRegeneration=false
        try {
            String[] bannedMods = {
                    "mutantmonsters", "enhancedai", "insanelib",
                    "undead_revamp2", "appleskin", "zombieawareness",
                    "coroutil", "improvedmobs", "tenshilib"
            };
            List<String> stillLoaded = new ArrayList<>();
            for (String mid : bannedMods) {
                if (ModList.get().isLoaded(mid)) stillLoaded.add(mid);
            }
            boolean suppress = StarfallConfig.get().spawns().suppressHostileMonsters();
            boolean natRegen = ow.getGameRules().getBoolean(net.minecraft.world.level.GameRules.RULE_NATURAL_REGENERATION);
            r.check("monster_mods_removed", stillLoaded.isEmpty() && suppress && !natRegen,
                    "loaded=" + stillLoaded + " suppress=" + suppress + " natRegen=" + natRegen);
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

            // RC3: verify APC shuttle spawn -> dismount (zero overlap >= 1.5m) -> RTB transition
            try {
                double[] shStage = SupplyConvoyManager.resolveSafeHqRoadStaging(data,
                        data.getStructureRegistry().findBySlot("barracks_quarters"), hq.x() + 10, hq.y() + 1, hq.z() + 10, false);
                String targetOp = data.getWarfrontStore().allOutposts().stream()
                        .filter(o -> o.owner == WarfrontStore.Faction.FRIENDLY).map(o -> o.outpostId).findFirst().orElse("hq");
                String apcId = WarfrontSquadAiService.spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.FRIENDLY,
                        WarfrontSquadAiService.pickFriendlyShuttleEntityId(2),
                        List.of("rifleman", "heavy", "medic", "at"),
                        shStage[0], shStage[1], shStage[2], "hq", targetOp, anyEnemyOp, false);
                WarfrontStore.SquadUnitRecord apcRec = apcId != null ? ws.getUnit(apcId) : null;
                int dm = apcRec != null ? WarfrontSquadAiService.dismountShuttlePassengers(ow, data, apcRec, false) : 0;
                List<WarfrontStore.SquadUnitRecord> pax = new ArrayList<>();
                if (apcRec != null) {
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.squadId.equals(apcRec.squadId) && !u.isVehicle) pax.add(u);
                    }
                }
                double minSep = Double.MAX_VALUE;
                boolean allClear = pax.size() == 4;
                for (int a = 0; a < pax.size(); a++) {
                    if (!pax.get(a).ridingVehicleId.isEmpty()) allClear = false;
                    for (int b = a + 1; b < pax.size(); b++) {
                        double d = Math.hypot(pax.get(a).x - pax.get(b).x, pax.get(a).z - pax.get(b).z);
                        if (d < minSep) minSep = d;
                    }
                }
                boolean rtbOk = apcRec != null && apcRec.shuttleReturning && "hq".equals(apcRec.targetOutpostId);
                r.check("apc_shuttle_dismount_and_rtb", dm == 4 && allClear && minSep >= 1.5 && rtbOk,
                        "dm=" + dm + " minSep=" + String.format(Locale.ROOT, "%.2f", minSep) + " rtb=" + rtbOk);
                // Clean up test shuttle + squad so tick budget stays representative
                if (apcRec != null) {
                    WarfrontSquadAiService.discardUnitEntity(ow, ws, apcRec);
                    ws.removeUnit(apcRec.id);
                    for (WarfrontStore.SquadUnitRecord p : pax) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, p);
                        ws.removeUnit(p.id);
                    }
                }
            } catch (Throwable t) {
                r.check("apc_shuttle_dismount_and_rtb", false, t.toString());
            }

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

        // 8. RC4: Long-range (>=950m) shuttle retains passengers past 2400t and dismounts within contestRadius <= 24.0m
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            String tmpOpId = "rc4_probe_long_op";
            int tx = hq.x() + 1000;
            int ty = hq.y();
            int tz = hq.z();
            double distToTarget = Math.hypot(tx - hq.x(), tz - hq.z());
            StructureRegistry.StructureEntry tmpOp = new StructureRegistry.StructureEntry(
                    tmpOpId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2",
                    "", 2, 2, tx - 17, ty - 1, tz - 17, 0, tx - 17, ty - 1, tz - 17, tx + 17, ty + 12, tz + 17,
                    tx - 17, tz - 17, tx + 17, tz + 17,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            reg.register(tmpOp);
            String apcId = null;
            List<WarfrontStore.SquadUnitRecord> pax = new ArrayList<>();
            try {
                apcId = WarfrontSquadAiService.spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.FRIENDLY,
                        WarfrontSquadAiService.pickFriendlyShuttleEntityId(0),
                        List.of("rifleman", "heavy", "medic", "at"),
                        hq.x() + 8.0, hq.y() + 1.0, hq.z() + 8.0, "hq", tmpOpId, "", false);
                WarfrontStore.SquadUnitRecord apc = apcId != null ? ws.getUnit(apcId) : null;
                boolean vehTypeOk = apc != null && ("fcp:fmtv".equals(apc.entityType) || "fcp:hmmwv_cargo".equals(apc.entityType));
                if (apc != null) {
                    // Advance shuttle past old 2400t cap while still far from dropPos -> MUST NOT dump passengers!
                    apc.shuttleAgeTicks = 2500;
                    apc.x = hq.x() + 500.0;
                    apc.z = hq.z();
                    int stride = Math.max(1, StarfallConfig.get().warfront().aiTickSliceStride());
                    for (int k = 0; k < stride; k++) {
                        WarfrontSquadAiService.tick(srv, ow, data, 100 + k, false);
                    }
                }
                boolean retainedPast2400 = apc != null && !apc.shuttleReturning;
                int stillRiding = 0;
                if (apc != null) {
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (apc.id.equals(u.ridingVehicleId) && u.alive) stillRiding++;
                    }
                    // Place shuttle at exterior drop point (19.5m from center) and dismount
                    apc.x = tx - 19.5;
                    apc.y = ty + 1.0;
                    apc.z = tz;
                    apc.headingYaw = -90.0f;
                    int dm = WarfrontSquadAiService.dismountShuttlePassengers(ow, data, apc, false);
                    double maxR = 0.0;
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.squadId.equals(apc.squadId) && !u.isVehicle) {
                            pax.add(u);
                            double rFromOp = Math.hypot(u.x - (tx + 0.5), u.z - (tz + 0.5));
                            if (rFromOp > maxR) maxR = rFromOp;
                        }
                    }
                    boolean insideContest = dm == 4 && pax.size() == 4 && maxR <= StarfallConfig.get().warfront().contestRadius();
                    r.check("rc4_long_range_shuttle_full_route_dismount",
                            distToTarget >= 950.0 && vehTypeOk && retainedPast2400 && stillRiding == 4 && insideContest,
                            String.format(Locale.ROOT, "dist=%.0fm veh=%s retained2500=%s riding=%d dm=%d maxR=%.2fm",
                                    distToTarget, apc.entityType, retainedPast2400, stillRiding, dm, maxR));
                } else {
                    r.check("rc4_long_range_shuttle_full_route_dismount", false, "shuttle spawn returned null");
                }
            } finally {
                if (apcId != null) {
                    WarfrontStore.SquadUnitRecord apc = ws.getUnit(apcId);
                    if (apc != null) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, apc);
                        ws.removeUnit(apc.id);
                    }
                }
                for (WarfrontStore.SquadUnitRecord p : pax) {
                    WarfrontSquadAiService.discardUnitEntity(ow, ws, p);
                    ws.removeUnit(p.id);
                }
                reg.remove(tmpOpId);
            }
        } catch (Throwable t) {
            r.check("rc4_long_range_shuttle_full_route_dismount", false, t.toString());
        }

        // 9. RC4: Multi-tick head-on right-hand passing (opposite world-space X offsets, speed > 0, zero deadlock)
        try {
            var logCfg = StarfallConfig.get().logistics();
            var pathS = com.starfall.bastion.logistics.ConvoySplinePath.fromWaypoints(List.of(
                    new double[]{0.0, 64.0, 0.0, 1.0}, new double[]{0.0, 64.0, 80.0, 1.0}), logCfg);
            var pathN = com.starfall.bastion.logistics.ConvoySplinePath.fromWaypoints(List.of(
                    new double[]{0.0, 64.0, 80.0, 1.0}, new double[]{0.0, 64.0, 0.0, 1.0}), logCfg);
            LogisticsStore.ConvoyMissionRecord mS = new LogisticsStore.ConvoyMissionRecord("rc4_s");
            mS.x = 0.0; mS.z = 12.0; mS.headingYaw = 0.0; mS.splineS = 12.0; mS.currentSpeed = 0.30;
            LogisticsStore.ConvoyMissionRecord mN = new LogisticsStore.ConvoyMissionRecord("rc4_n");
            mN.x = 0.0; mN.z = 68.0; mN.headingYaw = 180.0; mN.splineS = 12.0; mN.currentSpeed = 0.30;
            double latS = 0.0;
            double latN = 0.0;
            double minCmdSpd = Double.MAX_VALUE;
            double crossGap = 0.0;
            double crossXS = 0.0;
            double crossXN = 0.0;
            boolean crossed = false;
            for (int t = 0; t < 180; t++) {
                var agS = new com.starfall.bastion.logistics.ConvoyKinematicsLogic.TrafficAgent("vS", mS.x, mS.z, mS.headingYaw, mS.currentSpeed, false);
                var agN = new com.starfall.bastion.logistics.ConvoyKinematicsLogic.TrafficAgent("vN", mN.x, mN.z, mN.headingYaw, mN.currentSpeed, false);
                var adjS = com.starfall.bastion.logistics.ConvoyKinematicsLogic.evaluateTrafficInteraction(
                        "vS", mS.x, mS.z, mS.headingYaw, 0.45, 1, false, false, mS.splineS, 80.0 - mS.splineS, List.of(agS, agN));
                var adjN = com.starfall.bastion.logistics.ConvoyKinematicsLogic.evaluateTrafficInteraction(
                        "vN", mN.x, mN.z, mN.headingYaw, 0.45, 1, false, false, mN.splineS, 80.0 - mN.splineS, List.of(agS, agN));
                minCmdSpd = Math.min(minCmdSpd, Math.min(adjS.maxSpeed(), adjN.maxSpeed()));
                latS = com.starfall.bastion.logistics.ConvoyKinematicsLogic.rampLateralOffset(latS, adjS.targetLateralOffsetD(), 0.08);
                latN = com.starfall.bastion.logistics.ConvoyKinematicsLogic.rampLateralOffset(latN, adjN.targetLateralOffsetD(), 0.08);
                com.starfall.bastion.logistics.ConvoyKinematicsLogic.stepRppSplineTick(mS, pathS, adjS.maxSpeed(), latS, false, logCfg);
                com.starfall.bastion.logistics.ConvoyKinematicsLogic.stepRppSplineTick(mN, pathN, adjN.maxSpeed(), latN, false, logCfg);
                if (!crossed && mS.z >= mN.z) {
                    crossed = true;
                    crossXS = mS.x;
                    crossXN = mN.x;
                    crossGap = Math.abs(mS.x - mN.x);
                }
            }
            boolean oppSign = crossed && crossXS < -0.9 && crossXN > 0.9 && crossGap >= 2.0;
            boolean noDeadlock = minCmdSpd > 0.0 && mS.z > 55.0 && mN.z < 25.0;
            r.check("rc4_head_on_right_hand_passing", oppSign && noDeadlock,
                    String.format(Locale.ROOT, "crossed=%s crossXS=%.2f crossXN=%.2f gap=%.2f minSpd=%.2f endZS=%.1f endZN=%.1f",
                            crossed, crossXS, crossXN, crossGap, minCmdSpd, mS.z, mN.z));
        } catch (Throwable t) {
            r.check("rc4_head_on_right_hand_passing", false, t.toString());
        }

        // 10. HIGH-1 & HIGH-2: Non-kinematic player vehicle cannot push (supportEntities/preventStacking)
        //     or damage (crushEntities / VehicleHooks.filterCrushTargets) a kinematic warfront vehicle.
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            double bx = hq.x() + 12.5;
            double by = hq.y() + 1.0;
            double bz = hq.z() + 12.5;
            var kinType = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getOptional(
                    net.minecraft.resources.ResourceLocation.parse("superbwarfare:sodayo_pick_up_hmg")).orElse(null);
            if (kinType == null) {
                r.check("high1_2_kinematic_collision_crush_guard", false, "missing vehicle type superbwarfare:sodayo_pick_up_hmg");
            } else {
                Entity kinEnt = kinType.create(ow);
                Entity ramEnt = kinType.create(ow);
                try {
                    boolean kinOk = kinEnt instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity
                            && kinEnt instanceof ConvoyVehicleAccess
                            && ramEnt instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
                    if (!kinOk) {
                        r.check("high1_2_kinematic_collision_crush_guard", false, "created entities not VehicleEntity");
                    } else {
                        var kinVe = (com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity) kinEnt;
                        var ramVe = (com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity) ramEnt;
                        ((ConvoyVehicleAccess) kinVe).starfall$setWarfrontControlled(true);
                        kinVe.setPos(bx, by, bz);
                        ramVe.setPos(bx - 1.0, by, bz);
                        ow.addFreshEntity(kinVe);
                        ow.addFreshEntity(ramVe);
                        double startX = kinVe.getX();
                        double startY = kinVe.getY();
                        double startZ = kinVe.getZ();
                        float startHp = kinVe.getHealth();
                        ramVe.setDeltaMovement(0.55, 0.0, 0.0);
                        ramVe.preventStacking();
                        ramVe.supportEntities();
                        ramVe.crushEntities();
                        double moved = Math.sqrt(Math.pow(kinVe.getX() - startX, 2)
                                + Math.pow(kinVe.getY() - startY, 2)
                                + Math.pow(kinVe.getZ() - startZ, 2));
                        float hpDrop = startHp - kinVe.getHealth();
                        List<Entity> filt = com.starfall.bastion.logistics.VehicleHooks.filterCrushTargets(ramVe, List.of(kinVe, ramVe));
                        boolean filterOk = !filt.contains(kinVe) && filt.contains(ramVe);
                        boolean ok = moved < 1e-4 && hpDrop < 1e-4 && filterOk;
                        r.check("high1_2_kinematic_collision_crush_guard", ok,
                                String.format(Locale.ROOT, "moved=%.5f hpDrop=%.3f filterExcludesKin=%s filterKeepsNormal=%s",
                                        moved, hpDrop, !filt.contains(kinVe), filt.contains(ramVe)));
                    }
                } finally {
                    if (kinEnt != null) kinEnt.discard();
                    if (ramEnt != null) ramEnt.discard();
                }
            }
        } catch (Throwable t) {
            r.check("high1_2_kinematic_collision_crush_guard", false, t.toString());
        }

        // 11. HIGH-4a: 45-deg diagonal outpost corner dismount keeps all 4 passengers outside r=17.5m,
        //     within 22.5m (< contestRadius=24.0m), AND properly separated (minSep >= 2.0m).
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            String tmpOpId = "high4_diag_op";
            int tx = hq.x() + 200;
            int ty = hq.y();
            int tz = hq.z() + 200;
            StructureRegistry.StructureEntry tmpOp = new StructureRegistry.StructureEntry(
                    tmpOpId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2",
                    "", 2, 2, tx - 24, ty - 1, tz - 24, 0, tx - 24, ty - 1, tz - 24, tx + 24, ty + 14, tz + 24,
                    tx - 24, tz - 24, tx + 24, tz + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            reg.register(tmpOp);
            WarfrontStore.SquadUnitRecord apc = new WarfrontStore.SquadUnitRecord("high4_apc");
            List<WarfrontStore.SquadUnitRecord> pax = new ArrayList<>();
            try {
                double ocx = tx + 0.5;
                double ocz = tz + 0.5;
                apc.alive = true;
                apc.isVehicle = true;
                apc.isShuttleApc = true;
                apc.virtualized = true;
                apc.squadId = "high4_diag_sq";
                apc.faction = WarfrontStore.Faction.FRIENDLY;
                apc.targetOutpostId = tmpOpId;
                apc.originStopId = "hq";
                apc.headingYaw = -135.0f;
                // 45-deg diagonal corner at r = 27.58m (inside <= 30.0m nearOutpostDrop zone)
                apc.x = ocx + 19.5;
                apc.y = ty + 1.0;
                apc.z = ocz + 19.5;
                ws.putUnit(apc);
                for (int s = 0; s < 4; s++) {
                    WarfrontStore.SquadUnitRecord p = new WarfrontStore.SquadUnitRecord("high4_p" + s);
                    p.alive = true;
                    p.virtualized = true;
                    p.squadId = apc.squadId;
                    p.faction = WarfrontStore.Faction.FRIENDLY;
                    p.slotIndex = s;
                    p.ridingVehicleId = apc.id;
                    p.x = apc.x; p.y = apc.y; p.z = apc.z;
                    ws.putUnit(p);
                    pax.add(p);
                }
                int dm = WarfrontSquadAiService.dismountShuttlePassengers(ow, data, apc, false);
                double minR = Double.MAX_VALUE;
                double maxR = 0.0;
                double minSep = Double.MAX_VALUE;
                for (int i = 0; i < pax.size(); i++) {
                    double ri = Math.hypot(pax.get(i).x - ocx, pax.get(i).z - ocz);
                    minR = Math.min(minR, ri);
                    maxR = Math.max(maxR, ri);
                    for (int j = i + 1; j < pax.size(); j++) {
                        double d = Math.hypot(pax.get(i).x - pax.get(j).x, pax.get(i).z - pax.get(j).z);
                        minSep = Math.min(minSep, d);
                    }
                }
                boolean ok = dm == 4 && minR >= 18.5 && maxR <= 22.5 && minSep >= 2.0;
                r.check("high4_diagonal_dismount_spacing", ok,
                        String.format(Locale.ROOT, "dm=%d minR=%.2fm maxR=%.2fm minSep=%.2fm", dm, minR, maxR, minSep));
            } finally {
                ws.removeUnit(apc.id);
                for (WarfrontStore.SquadUnitRecord p : pax) ws.removeUnit(p.id);
                reg.remove(tmpOpId);
            }
        } catch (Throwable t) {
            r.check("high4_diagonal_dismount_spacing", false, t.toString());
        }

        // 12. HIGH-4b: Loaded OutpostContestAndContractService uses exact circular contestRadius=24.0m
        //     around the (+0.5, +0.5) center (excludes AABB corner at +23,+23; counts +22.5,0).
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            String tmpOpId = "high4_circle_op";
            int tx = hq.x();
            int ty = hq.y() + 40;
            int tz = hq.z();
            double ocx = tx + 0.5;
            double ocz = tz + 0.5;
            StructureRegistry.StructureEntry tmpOp = new StructureRegistry.StructureEntry(
                    tmpOpId, StructureRegistry.StructureKind.OUTPOST_ENEMY, "outposts/enemy_universal_t1",
                    "", 1, 1, tx - 24, ty - 1, tz - 24, 0, tx - 24, ty - 1, tz - 24, tx + 24, ty + 14, tz + 24,
                    tx - 24, tz - 24, tx + 24, tz + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            WarfrontStore.OutpostWarState st = new WarfrontStore.OutpostWarState(tmpOpId, WarfrontStore.Faction.ENEMY, 1, 40);
            st.contestProgress = 0.0;
            ws.putOutpost(st);
            reg.register(tmpOp);
            net.minecraft.world.entity.decoration.ArmorStand dummy = null;
            try {
                // Force-load entity chunk at center if needed and confirm loaded
                ow.getChunk(tx >> 4, tz >> 4);
                dummy = new net.minecraft.world.entity.decoration.ArmorStand(ow, ocx + 23.0, ty + 2.0, ocz + 23.0);
                dummy.addTag(WarfrontSquadAiService.TAG_WF_FRIENDLY);
                ow.addFreshEntity(dummy);
                OutpostContestAndContractService.tick(srv, ow, data, 20);
                double cornerProg = st.contestProgress;

                dummy.teleportTo(ocx + 22.5, ty + 2.0, ocz);
                OutpostContestAndContractService.tick(srv, ow, data, 20);
                double insideProg = st.contestProgress;

                boolean loaded = ow.isLoaded(BlockPos.containing(ocx, ty + 2.0, ocz));
                boolean ok = loaded && cornerProg == 0.0 && insideProg > 0.0;
                r.check("high4_contest_circle_vs_aabb_corner", ok,
                        String.format(Locale.ROOT, "loaded=%s cornerProg=%.3f insideProg=%.3f", loaded, cornerProg, insideProg));
            } finally {
                if (dummy != null) dummy.discard();
                reg.remove(tmpOpId);
                ws.removeOutpost(tmpOpId);
            }
        } catch (Throwable t) {
            r.check("high4_contest_circle_vs_aabb_corner", false, t.toString());
        }

        // 13. RC5: Campaign start warmup (delayed enemy skirmish >= 3600t + starting friendly outpost grace)
        try {
            boolean warmupOk = r.warmupChecked && r.warmupSkirmishCd >= 3600
                    && r.warmupFriendlyOpCount > 0 && r.warmupGraceOkCount == r.warmupFriendlyOpCount;
            r.check("rc5_startup_warmup_and_grace", warmupOk,
                    String.format(Locale.ROOT, "checked=%s skirmishCd=%d friendlyOps=%d graced=%d",
                            r.warmupChecked, r.warmupSkirmishCd, r.warmupFriendlyOpCount, r.warmupGraceOkCount));
        } catch (Throwable t) {
            r.check("rc5_startup_warmup_and_grace", false, t.toString());
        }

        // 14. RC5: Real physical fcp:fmtv (73 HP) shuttle survives 20 consecutive ticks with real maxHp synced,
        //     shuttleReturning=false, all 4 passengers mounted, and physical entity alive!
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            String tmpOpId = "rc5_probe_fmtv_op";
            int tx = hq.x() + 600;
            int ty = hq.y();
            int tz = hq.z();
            StructureRegistry.StructureEntry tmpOp = new StructureRegistry.StructureEntry(
                    tmpOpId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t2",
                    "", 2, 2, tx - 17, ty - 1, tz - 17, 0, tx - 17, ty - 1, tz - 17, tx + 17, ty + 12, tz + 17,
                    tx - 17, tz - 17, tx + 17, tz + 17,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            reg.register(tmpOp);
            String apcId = null;
            List<WarfrontStore.SquadUnitRecord> pax = new ArrayList<>();
            try {
                String vehType = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.containsKey(
                        net.minecraft.resources.ResourceLocation.parse("fcp:fmtv"))
                        ? "fcp:fmtv" : WarfrontSquadAiService.pickFriendlyShuttleEntityId(0);
                double[] shStage = SupplyConvoyManager.resolveSafeHqRoadStaging(data,
                        reg.findBySlot("barracks_quarters"), hq.x() + 8.0, hq.y() + 1.0, hq.z() + 8.0, false);
                apcId = WarfrontSquadAiService.spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.FRIENDLY,
                        vehType, List.of("rifleman", "heavy", "medic", "at"),
                        shStage[0], shStage[1], shStage[2], "hq", tmpOpId, "", true);
                WarfrontStore.SquadUnitRecord apc = apcId != null ? ws.getUnit(apcId) : null;
                if (apc != null) {
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.squadId.equals(apc.squadId) && !u.isVehicle) pax.add(u);
                    }
                    for (int k = 0; k < 20; k++) {
                        WarfrontSquadAiService.tick(srv, ow, data, 500 + k, false);
                    }
                }
                Entity ent = apc != null ? WarfrontSquadAiService.findEntity(ow, apc.entityUuid) : null;
                float veMax = (ent instanceof com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity ve) ? ve.getMaxHealth() : -1.0f;
                int mountedCount = 0;
                if (apc != null) {
                    for (WarfrontStore.SquadUnitRecord p : pax) {
                        if (p.alive && apc.id.equals(p.ridingVehicleId)) mountedCount++;
                    }
                }
                boolean hpSynced = apc != null && veMax > 0.0f && Math.abs(apc.maxHp - veMax) < 0.05f;
                boolean ok = apc != null && ent != null && hpSynced && !apc.shuttleReturning && mountedCount == 4;
                r.check("rc5_fmtv_maxhp_sync_and_retention", ok,
                        String.format(Locale.ROOT, "veh=%s maxHp=%.1f veMax=%.1f hp=%.1f ret=%s mounted=%d entAlive=%s",
                                apc != null ? apc.entityType : "null",
                                apc != null ? apc.maxHp : -1.0f,
                                veMax,
                                apc != null ? apc.hp : -1.0f,
                                apc != null ? apc.shuttleReturning : "null",
                                mountedCount,
                                ent != null));

                // Verify dead-ring vehicle fallback executes on an off-stride tick (20 TPS, not 1/stride)
                boolean offStrideOk = false;
                long recordedBt = -1L;
                int apcIdx = -1;
                int stride = Math.max(1, StarfallConfig.get().warfront().aiTickSliceStride());
                if (apc != null && ent != null && stride > 1) {
                    List<WarfrontStore.SquadUnitRecord> snap = ws.allUnitsSnapshot();
                    for (int si = 0; si < snap.size(); si++) {
                        if (apc.id.equals(snap.get(si).id)) {
                            apcIdx = si;
                            break;
                        }
                    }
                    if (apcIdx >= 0) {
                        int offTick = apcIdx + 1;
                        if ((apcIdx % stride) == (offTick % stride)) offTick++;
                        WarfrontSquadAiService.clearVehicleStepTickForTest(apc.id);
                        WarfrontSquadAiService.tick(srv, ow, data, offTick, false);
                        recordedBt = WarfrontSquadAiService.getLastVehicleBaseTick(apc.id);
                        offStrideOk = (recordedBt == ow.getGameTime());
                    }
                } else if (apc != null && ent != null && stride == 1) {
                    offStrideOk = true;
                    recordedBt = WarfrontSquadAiService.getLastVehicleBaseTick(apc.id);
                }
                r.check("rc5_dead_ring_vehicle_offstride", offStrideOk,
                        String.format(Locale.ROOT, "stride=%d idx=%d lastBt=%d gameTime=%d",
                                stride, apcIdx, recordedBt, ow.getGameTime()));
            } finally {
                if (apcId != null) {
                    WarfrontStore.SquadUnitRecord apc = ws.getUnit(apcId);
                    if (apc != null) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, apc);
                        ws.removeUnit(apc.id);
                    }
                }
                for (WarfrontStore.SquadUnitRecord p : pax) {
                    WarfrontSquadAiService.discardUnitEntity(ow, ws, p);
                    ws.removeUnit(p.id);
                }
                reg.remove(tmpOpId);
            }
        } catch (Throwable t) {
            r.check("rc5_fmtv_maxhp_sync_and_retention", false, t.toString());
        }

        // 15. RC5: Fixed outpost approach anchor stability + polygon HQ isInsideHqBounds
        try {
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            String tmpOpId = "rc5_anchor_op";
            int tx = hq.x() + 200;
            int tz = hq.z() + 200;
            StructureRegistry.StructureEntry tmpOp = new StructureRegistry.StructureEntry(
                    tmpOpId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t1",
                    "", 1, 1, tx - 24, hq.y() - 1, tz - 24, 0, tx - 24, hq.y() - 1, tz - 24, tx + 24, hq.y() + 12, tz + 24,
                    tx - 24, tz - 24, tx + 24, tz + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            reg.register(tmpOp);
            try {
                WarfrontStore.SquadUnitRecord u = new WarfrontStore.SquadUnitRecord("rc5_u");
                u.squadId = "rc5_sq";
                u.originStopId = "hq";
                u.slotIndex = 1;
                u.x = tx + 50.0; u.z = tz + 5.0;
                double[] p1 = WarfrontSquadAiService.resolveOutpostPointForUnit(data, tmpOp, u);
                u.x = tx - 50.0; u.z = tz - 45.0;
                double[] p2 = WarfrontSquadAiService.resolveOutpostPointForUnit(data, tmpOp, u);
                boolean stableAnchor = Math.hypot(p1[0] - p2[0], p1[2] - p2[2]) < 1e-6;

                StructureRegistry.HqCompoundState origHq = reg.getHqState();
                boolean polyOk = true;
                try {
                    List<int[]> oct = List.of(
                            new int[]{-60, -100}, new int[]{60, -100},
                            new int[]{100, -60}, new int[]{100, 60},
                            new int[]{60, 100}, new int[]{-60, 100},
                            new int[]{-100, 60}, new int[]{-100, -60}
                    );
                    reg.setHqState(new StructureRegistry.HqCompoundState(
                            0, 64, 0, "plains", 64, -100, -100, 100, 100, true, true, 100, 100, oct));
                    polyOk = SupplyConvoyManager.isInsideHqBounds(reg, 0.0, 0.0)
                            && !SupplyConvoyManager.isInsideHqBounds(reg, 95.0, 95.0);
                } finally {
                    reg.setHqState(origHq);
                }
                r.check("rc5_fixed_anchor_and_polygon_hq", stableAnchor && polyOk,
                        String.format(Locale.ROOT, "stableAnchor=%s polyOk=%s", stableAnchor, polyOk));
            } finally {
                reg.remove(tmpOpId);
            }
        } catch (Throwable t) {
            r.check("rc5_fixed_anchor_and_polygon_hq", false, t.toString());
        }

        // 16. RC5: ChunkSectionBatchWriter.applyBatch lifts a buried Mob out of newly placed solid blocks
        try {
            SiteAnchor hq = data.getHqAnchor();
            int bx = hq.x() + 18;
            int by = hq.y() + 28;
            int bz = hq.z() + 18;
            net.minecraft.world.entity.npc.Villager v = net.minecraft.world.entity.EntityType.VILLAGER.create(ow);
            if (v == null) {
                r.check("rc5_batch_writer_lift_buried_mob", false, "failed to create villager");
            } else {
                try {
                    ow.setBlock(new BlockPos(bx, by - 1, bz), Blocks.STONE.defaultBlockState(), 2);
                    ow.setBlock(new BlockPos(bx, by, bz), Blocks.AIR.defaultBlockState(), 2);
                    ow.setBlock(new BlockPos(bx, by + 1, bz), Blocks.AIR.defaultBlockState(), 2);
                    ow.setBlock(new BlockPos(bx, by + 2, bz), Blocks.AIR.defaultBlockState(), 2);
                    v.moveTo(bx + 0.5, by, bz + 0.5, 0.0f, 0.0f);
                    ow.addFreshEntity(v);
                    List<com.starfall.bastion.building.ChunkSectionBatchWriter.BlockEdit> edits = List.of(
                            new com.starfall.bastion.building.ChunkSectionBatchWriter.BlockEdit(bx, by, bz, Blocks.STONE.defaultBlockState()),
                            new com.starfall.bastion.building.ChunkSectionBatchWriter.BlockEdit(bx, by + 1, bz, Blocks.STONE.defaultBlockState())
                    );
                    com.starfall.bastion.building.ChunkSectionBatchWriter.applyBatch(
                            ow, edits, 0, edits.size(), Long.MAX_VALUE, StarfallConfig.get().buildings());
                    boolean liftedOk = !v.isInWall() && v.getY() >= by + 1.9;
                    // Also confirm noPhysics (spectator) entities are NOT popped out by liftBuriedEntitiesInBox
                    v.moveTo(bx + 0.5, by, bz + 0.5, 0.0f, 0.0f);
                    v.noPhysics = true;
                    com.starfall.bastion.building.ChunkSectionBatchWriter.liftBuriedEntitiesInBox(
                            ow, bx, by, bz, bx, by + 1, bz);
                    boolean noPhysUnmoved = Math.abs(v.getY() - by) < 0.05;
                    v.noPhysics = false;
                    r.check("rc5_batch_writer_lift_buried_mob", liftedOk && noPhysUnmoved,
                            String.format(Locale.ROOT, "liftedOk=%s noPhysUnmoved=%s specY=%.2f by=%d",
                                    liftedOk, noPhysUnmoved, v.getY(), by));
                } finally {
                    v.discard();
                    ow.setBlock(new BlockPos(bx, by - 1, bz), Blocks.AIR.defaultBlockState(), 2);
                    ow.setBlock(new BlockPos(bx, by, bz), Blocks.AIR.defaultBlockState(), 2);
                    ow.setBlock(new BlockPos(bx, by + 1, bz), Blocks.AIR.defaultBlockState(), 2);
                }
            }
        } catch (Throwable t) {
            r.check("rc5_batch_writer_lift_buried_mob", false, t.toString());
        }

        // 17. RC5: Lost outpost dynamically retargets HOLD_OUTPOSTS friendly squads & outbound shuttles
        try {
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            String tmpLost = "rc5_retarget_lost";
            StructureRegistry.StructureEntry lostEntry = new StructureRegistry.StructureEntry(
                    tmpLost, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t1",
                    "", 1, 1, hq.x() + 180, hq.y() - 1, hq.z() - 24, 0, hq.x() + 180, hq.y() - 1, hq.z() - 24,
                    hq.x() + 228, hq.y() + 12, hq.z() + 24, hq.x() + 180, hq.z() - 24, hq.x() + 228, hq.z() + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            reg.register(lostEntry);
            WarfrontStore.OutpostWarState lostState = new WarfrontStore.OutpostWarState(tmpLost, WarfrontStore.Faction.FRIENDLY, 1, 40);
            ws.putOutpost(lostState);
            WarfrontStore.FriendlyGlobalOrder prevOrder = ws.getFriendlyOrder();
            ws.setFriendlyOrder(WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS);

            WarfrontStore.SquadUnitRecord shuttle = new WarfrontStore.SquadUnitRecord("rc5_rt_apc");
            shuttle.alive = true; shuttle.virtualized = true; shuttle.faction = WarfrontStore.Faction.FRIENDLY;
            shuttle.isVehicle = true; shuttle.isShuttleApc = true; shuttle.shuttleReturning = false;
            shuttle.targetOutpostId = tmpLost; shuttle.squadId = "rc5_rt_sq";
            ws.putUnit(shuttle);

            WarfrontStore.SquadUnitRecord rider = new WarfrontStore.SquadUnitRecord("rc5_rt_rider");
            rider.alive = true; rider.virtualized = true; rider.faction = WarfrontStore.Faction.FRIENDLY;
            rider.ridingVehicleId = shuttle.id; rider.targetOutpostId = tmpLost; rider.squadId = "rc5_rt_sq";
            ws.putUnit(rider);

            WarfrontStore.SquadUnitRecord inf = new WarfrontStore.SquadUnitRecord("rc5_rt_inf");
            inf.alive = true; inf.virtualized = true; inf.faction = WarfrontStore.Faction.FRIENDLY;
            inf.targetOutpostId = tmpLost; inf.squadId = "rc5_rt_inf_sq";
            ws.putUnit(inf);

            WarfrontStore.SquadUnitRecord peerPatrol = new WarfrontStore.SquadUnitRecord("rc5_rt_peer");
            peerPatrol.alive = true; peerPatrol.virtualized = true; peerPatrol.faction = WarfrontStore.Faction.FRIENDLY;
            peerPatrol.targetOutpostId = "hq"; peerPatrol.patrolPeerOutpostId = tmpLost; peerPatrol.patrolReverse = true;
            peerPatrol.squadId = "rc5_rt_peer_sq";
            ws.putUnit(peerPatrol);

            try {
                OutpostContestAndContractService.flipOutpostOwnership(srv, ow, data, lostState, WarfrontStore.Faction.ENEMY);
                boolean ok = !tmpLost.equals(shuttle.targetOutpostId)
                        && !tmpLost.equals(rider.targetOutpostId)
                        && !tmpLost.equals(inf.targetOutpostId)
                        && peerPatrol.patrolPeerOutpostId.isEmpty()
                        && !peerPatrol.patrolReverse;
                r.check("rc5_lost_outpost_retargets_outbound_units", ok,
                        String.format(Locale.ROOT, "shuttle=%s rider=%s inf=%s peer='%s'",
                                shuttle.targetOutpostId, rider.targetOutpostId, inf.targetOutpostId, peerPatrol.patrolPeerOutpostId));
            } finally {
                ws.removeUnit(shuttle.id);
                ws.removeUnit(rider.id);
                ws.removeUnit(inf.id);
                ws.removeUnit(peerPatrol.id);
                ws.removeOutpost(tmpLost);
                reg.remove(tmpLost);
                ws.setFriendlyOrder(prevOrder);
            }
        } catch (Throwable t) {
            r.check("rc5_lost_outpost_retargets_outbound_units", false, t.toString());
        }

        // 18. RC6: All 15 HQ_SLOT, 4 HQ_GATE, and HQ_BASTION entries remain intact with solid blocks above groundY,
        //     and SlicedBuildScheduler strictly enforces HQ_BUILD FIFO even when head cursor chunk is unloaded.
        try {
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            int slotCount = 0;
            int gateCount = 0;
            int bastionCount = 0;
            List<String> emptyStructures = new ArrayList<>();
            for (StructureRegistry.StructureEntry se : reg.all()) {
                boolean isSlot = se.kind() == StructureRegistry.StructureKind.HQ_SLOT;
                boolean isGate = se.kind() == StructureRegistry.StructureKind.HQ_GATE;
                boolean isBastion = se.kind() == StructureRegistry.StructureKind.HQ_BASTION;
                if (!isSlot && !isGate && !isBastion) continue;
                if (isSlot) slotCount++;
                if (isGate) gateCount++;
                if (isBastion) bastionCount++;
                if (!se.materialized()) {
                    emptyStructures.add(se.id() + "(unmat)");
                    continue;
                }
                int scanMinY = Math.max(ow.getMinBuildHeight(), se.originY() + 1);
                int scanMaxY = Math.min(ow.getMaxBuildHeight() - 1, Math.max(scanMinY + 1, Math.min(se.maxY(), se.originY() + 10)));
                int nonAir = 0;
                BlockPos.MutableBlockPos mp = new BlockPos.MutableBlockPos();
                int cachedCx = Integer.MIN_VALUE;
                int cachedCz = Integer.MIN_VALUE;
                net.minecraft.world.level.chunk.LevelChunk chunk = null;
                for (int x = se.minX(); x <= se.maxX(); x++) {
                    int cx = x >> 4;
                    for (int z = se.minZ(); z <= se.maxZ(); z++) {
                        int cz = z >> 4;
                        if (cx != cachedCx || cz != cachedCz || chunk == null) {
                            chunk = ow.getChunk(cx, cz);
                            cachedCx = cx;
                            cachedCz = cz;
                        }
                        for (int y = scanMinY; y <= scanMaxY; y++) {
                            mp.set(x, y, z);
                            net.minecraft.world.level.block.state.BlockState bs = chunk.getBlockState(mp);
                            if (!bs.isAir() && !bs.is(Blocks.LIGHT)) {
                                nonAir++;
                                if (nonAir >= 15) break;
                            }
                        }
                        if (nonAir >= 15) break;
                    }
                    if (nonAir >= 15) break;
                }
                if (nonAir < 15) {
                    emptyStructures.add(se.id() + "(blocks=" + nonAir + ",oy=" + se.originY() + ")");
                }
            }
            // Test SlicedBuildScheduler strict FIFO with unloaded head HQ_BUILD ahead of loaded HQ_BUILD
            com.starfall.bastion.building.SlicedBuildScheduler testSched =
                    new com.starfall.bastion.building.SlicedBuildScheduler();
            int farX = hq.x() + 16000;
            int farZ = hq.z() + 16000;
            var farJob = new com.starfall.bastion.building.SlicedBuildScheduler.BuildJob(
                    "rc6_far_hq",
                    com.starfall.bastion.building.SlicedBuildScheduler.JobCategory.HQ_BUILD,
                    "rc6_far_struct",
                    List.of(new com.starfall.bastion.building.ChunkSectionBatchWriter.BlockEdit(farX, hq.y() + 1, farZ, Blocks.STONE.defaultBlockState())),
                    null
            );
            var nearJob = new com.starfall.bastion.building.SlicedBuildScheduler.BuildJob(
                    "rc6_near_hq",
                    com.starfall.bastion.building.SlicedBuildScheduler.JobCategory.HQ_BUILD,
                    "rc6_near_struct",
                    List.of(new com.starfall.bastion.building.ChunkSectionBatchWriter.BlockEdit(hq.x(), hq.y() + 25, hq.z(), Blocks.STONE.defaultBlockState())),
                    null
            );
            testSched.enqueue(farJob);
            testSched.enqueue(nearJob);
            boolean farWasUnloaded = ow.getChunkSource().getChunkNow(farX >> 4, farZ >> 4) == null;
            testSched.tick(ow, data, StarfallConfig.get().buildings());
            boolean fifoHeld = farWasUnloaded && nearJob.cursor == 0 && testSched.pendingJobCount() == 2;
            ow.setBlock(new BlockPos(hq.x(), hq.y() + 25, hq.z()), Blocks.AIR.defaultBlockState(), 2);
            boolean ok = slotCount >= 15 && gateCount == 4 && bastionCount >= 4 && emptyStructures.isEmpty() && fifoHeld;
            r.check("rc6_hq_slots_and_gates_intact", ok,
                    String.format(Locale.ROOT, "slots=%d gates=%d bastions=%d empty=%s farUnloaded=%s fifoHeld=%s",
                            slotCount, gateCount, bastionCount, emptyStructures, farWasUnloaded, fifoHeld));
        } catch (Throwable t) {
            r.check("rc6_hq_slots_and_gates_intact", false, t.toString());
        }

        // 19. RC6: Two-leg friendly shuttle advance (HQ -> friendly outpost drop -> dismounted troops march to enemy outpost)
        try {
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            String fOpId = "rc6_leg_f";
            String eOpId = "rc6_leg_e";
            int fx = hq.x() + 300;
            int fz = hq.z() + 300;
            int ex = hq.x() + 520;
            int ez = hq.z() + 300;
            StructureRegistry.StructureEntry fOp = new StructureRegistry.StructureEntry(
                    fOpId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t1",
                    "", 1, 1, fx - 24, hq.y() - 1, fz - 24, 0, fx - 24, hq.y() - 1, fz - 24, fx + 24, hq.y() + 12, fz + 24,
                    fx - 24, fz - 24, fx + 24, fz + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            StructureRegistry.StructureEntry eOp = new StructureRegistry.StructureEntry(
                    eOpId, StructureRegistry.StructureKind.OUTPOST_ENEMY, "outposts/enemy_universal_t1",
                    "", 1, 1, ex - 24, hq.y() - 1, ez - 24, 0, ex - 24, hq.y() - 1, ez - 24, ex + 24, hq.y() + 12, ez + 24,
                    ex - 24, ez - 24, ex + 24, ez + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            );
            reg.register(fOp);
            reg.register(eOp);
            ws.putOutpost(new WarfrontStore.OutpostWarState(fOpId, WarfrontStore.Faction.FRIENDLY, 1, 40));
            ws.putOutpost(new WarfrontStore.OutpostWarState(eOpId, WarfrontStore.Faction.ENEMY, 1, 40));
            WarfrontStore.FriendlyGlobalOrder prevOrder = ws.getFriendlyOrder();
            ws.setFriendlyOrder(WarfrontStore.FriendlyGlobalOrder.HOLD_OUTPOSTS);
            String apcId = null;
            List<WarfrontStore.SquadUnitRecord> pax = new ArrayList<>();
            try {
                apcId = WarfrontSquadAiService.spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.FRIENDLY,
                        WarfrontSquadAiService.pickFriendlyShuttleEntityId(0),
                        List.of("rifleman", "heavy", "medic", "at"),
                        fx + 20.5, hq.y() + 1.0, fz + 0.5, "hq", fOpId, eOpId, false);
                WarfrontStore.SquadUnitRecord apc = apcId != null ? ws.getUnit(apcId) : null;
                boolean outboundOk = apc != null && fOpId.equals(apc.targetOutpostId) && eOpId.equals(apc.patrolPeerOutpostId);
                int dm = apc != null ? WarfrontSquadAiService.dismountShuttlePassengers(ow, data, apc, false) : 0;
                if (apc != null) {
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.squadId.equals(apc.squadId) && !u.isVehicle) pax.add(u);
                    }
                }
                boolean advTargetOk = pax.size() == 4;
                boolean forwardPtOk = pax.size() == 4;
                for (WarfrontStore.SquadUnitRecord p : pax) {
                    if (!fOpId.equals(p.originStopId) || !eOpId.equals(p.targetOutpostId) || !p.patrolPeerOutpostId.isEmpty()) {
                        advTargetOk = false;
                    }
                    double[] goalPt = WarfrontSquadAiService.resolveOutpostPointForUnit(data, eOp, p);
                    if (Math.hypot(goalPt[0] - (ex + 0.5), goalPt[2] - (ez + 0.5)) > 23.0) {
                        forwardPtOk = false;
                    }
                }
                boolean apcRtbOk = apc != null && apc.shuttleReturning && "hq".equals(apc.targetOutpostId) && apc.patrolPeerOutpostId.isEmpty();
                r.check("rc6_dismount_marches_to_enemy_outpost", outboundOk && dm == 4 && advTargetOk && forwardPtOk && apcRtbOk,
                        String.format(Locale.ROOT, "outbound=%s dm=%d advTarget=%s fwdPt=%s apcRtb=%s",
                                outboundOk, dm, advTargetOk, forwardPtOk, apcRtbOk));
            } finally {
                if (apcId != null) {
                    WarfrontStore.SquadUnitRecord apc = ws.getUnit(apcId);
                    if (apc != null) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, apc);
                        ws.removeUnit(apc.id);
                    }
                }
                for (WarfrontStore.SquadUnitRecord p : pax) {
                    WarfrontSquadAiService.discardUnitEntity(ow, ws, p);
                    ws.removeUnit(p.id);
                }
                ws.removeOutpost(fOpId);
                ws.removeOutpost(eOpId);
                reg.remove(fOpId);
                reg.remove(eOpId);
                ws.setFriendlyOrder(prevOrder);
            }
        } catch (Throwable t) {
            r.check("rc6_dismount_marches_to_enemy_outpost", false, t.toString());
        }

        // 20. RC6: Enemy shuttle mid-highway combat-dismount + unmaterialized enemy outpost virtual garrison
        try {
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            String eSrcId = "rc6_mid_esrc";
            String fDstId = "rc6_mid_fdst";
            int sx = hq.x() + 900;
            int sz = hq.z() + 900;
            int dx = hq.x() + 600;
            int dz = hq.z() + 900;
            // Register eSrcId as UNMATERIALIZED (materialized=false) to verify virtual garrison spawning
            reg.register(new StructureRegistry.StructureEntry(
                    eSrcId, StructureRegistry.StructureKind.OUTPOST_ENEMY, "outposts/enemy_universal_t1",
                    "", 1, 1, sx - 24, hq.y() - 1, sz - 24, 0, sx - 24, hq.y() - 1, sz - 24, sx + 24, hq.y() + 12, sz + 24,
                    sx - 24, sz - 24, sx + 24, sz + 24,
                    StructureRegistry.BuildState.PLANNED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 0, 10, false, 1, List.of(), 0
            ));
            reg.register(new StructureRegistry.StructureEntry(
                    fDstId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t1",
                    "", 1, 1, dx - 24, hq.y() - 1, dz - 24, 0, dx - 24, hq.y() - 1, dz - 24, dx + 24, hq.y() + 12, dz + 24,
                    dx - 24, dz - 24, dx + 24, dz + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED, 10, 10, true, 1, List.of(), 0
            ));
            ws.putOutpost(new WarfrontStore.OutpostWarState(eSrcId, WarfrontStore.Faction.ENEMY, 1, 40));
            ws.putOutpost(new WarfrontStore.OutpostWarState(fDstId, WarfrontStore.Faction.FRIENDLY, 1, 40));
            WarfrontStore.SquadUnitRecord fNear = new WarfrontStore.SquadUnitRecord("rc6_mid_f");
            fNear.alive = true; fNear.virtualized = true; fNear.faction = WarfrontStore.Faction.FRIENDLY;
            fNear.x = sx - 120.0; fNear.y = hq.y() + 1.0; fNear.z = sz + 0.5;
            ws.putUnit(fNear);
            String eApcId = null;
            List<WarfrontStore.SquadUnitRecord> ePax = new ArrayList<>();
            try {
                // Enemy shuttle midway (~180m from fDstId) encounters fNear at 20m -> must dismount!
                eApcId = WarfrontSquadAiService.spawnShuttleWithSquad(ow, data, WarfrontStore.Faction.ENEMY,
                        WarfrontSquadAiService.pickEnemyShuttleEntityId(false),
                        List.of("rifleman", "heavy", "rifleman", "rifleman"),
                        sx - 100.0, hq.y() + 1.0, sz + 0.5, eSrcId, fDstId, "", false);
                WarfrontStore.SquadUnitRecord eApc = eApcId != null ? ws.getUnit(eApcId) : null;
                if (eApc != null) {
                    eApc.shuttleAgeTicks = 120;
                    for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                        if (u.squadId.equals(eApc.squadId) && !u.isVehicle) ePax.add(u);
                    }
                    int stride = Math.max(1, StarfallConfig.get().warfront().aiTickSliceStride());
                    for (int t = 0; t < stride + 2; t++) {
                        WarfrontSquadAiService.tick(srv, ow, data, 700 + t, false);
                        if (eApc.shuttleReturning) break;
                    }
                }
                boolean midDismountOk = eApc != null && eApc.shuttleReturning
                        && ePax.size() == 4 && ePax.stream().allMatch(p -> p.ridingVehicleId.isEmpty());

                // Move friendly unit within 140m of UNMATERIALIZED eSrcId -> virtual garrison must spawn!
                fNear.x = sx - 130.0;
                WarfrontSquadAiService.stepEnemyOutpostGarrisons(srv, ow, data, StarfallConfig.get().warfront());
                int vGar = 0;
                int pGar = 0;
                List<String> spawnedGarIds = new ArrayList<>();
                for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                    if (u.alive && u.isGarrison && eSrcId.equals(u.laneKey)) {
                        spawnedGarIds.add(u.id);
                        if (u.virtualized && u.entityUuid.isEmpty()) vGar++;
                        else pGar++;
                    }
                }
                boolean vGarOk = vGar > 0 && pGar == 0;
                // Flip eSrcId to FRIENDLY -> surviving enemy garrisons must be released (isGarrison=false, laneKey="")
                WarfrontStore.OutpostWarState eSrcSt = ws.getOutpost(eSrcId);
                WarfrontSquadAiService.onOutpostOwnershipChanged(ow, data, eSrcId, WarfrontStore.Faction.FRIENDLY);
                int orphanGar = 0;
                for (String gid : spawnedGarIds) {
                    WarfrontStore.SquadUnitRecord gu = ws.getUnit(gid);
                    if (gu != null && gu.alive && gu.isGarrison && eSrcId.equals(gu.laneKey)) orphanGar++;
                }
                for (String gid : spawnedGarIds) {
                    WarfrontStore.SquadUnitRecord gu = ws.getUnit(gid);
                    if (gu != null) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, gu);
                        ws.removeUnit(gid);
                    }
                }
                if (eSrcSt != null) eSrcSt.owner = WarfrontStore.Faction.ENEMY;
                r.check("rc6_enemy_shuttle_midroad_dismount_and_virtual_garrison", midDismountOk && vGarOk && orphanGar == 0,
                        String.format(Locale.ROOT, "midDismount=%s vGar=%d pGar=%d orphanGar=%d", midDismountOk, vGar, pGar, orphanGar));
            } finally {
                ws.removeUnit(fNear.id);
                if (eApcId != null) {
                    WarfrontStore.SquadUnitRecord eApc = ws.getUnit(eApcId);
                    if (eApc != null) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, eApc);
                        ws.removeUnit(eApc.id);
                    }
                }
                for (WarfrontStore.SquadUnitRecord p : ePax) {
                    WarfrontSquadAiService.discardUnitEntity(ow, ws, p);
                    ws.removeUnit(p.id);
                }
                for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                    if (u.isGarrison && eSrcId.equals(u.laneKey)) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                        ws.removeUnit(u.id);
                    }
                }
                ws.removeOutpost(eSrcId);
                ws.removeOutpost(fDstId);
                reg.remove(eSrcId);
                reg.remove(fDstId);
            }
        } catch (Throwable t) {
            r.check("rc6_enemy_shuttle_midroad_dismount_and_virtual_garrison", false, t.toString());
        }

        // 21. RC7: Capturing an outpost visually swaps its blueprint (enemy_universal_t1 -> friendly_universal_t1)
        //     and rebuilds world blocks in-place.
        try {
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            String opId = "rc7_swap_op";
            int ox = hq.x() + 450;
            int oy = hq.y() - 1;
            int oz = hq.z() - 450;
            var bcfg = StarfallConfig.get().buildings();
            var sched = com.starfall.bastion.building.BuildingEngineManager.getScheduler();
            StructureRegistry.StructureEntry enemyEntry = new StructureRegistry.StructureEntry(
                    opId, StructureRegistry.StructureKind.OUTPOST_ENEMY, "outposts/enemy_universal_t1",
                    "", 1, 1, ox, oy, oz, 0,
                    ox, oy, oz, ox + 48, oy + 14, oz + 48,
                    ox, oz, ox + 48, oz + 48,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    100, 100, true, 1, List.of(), 0
            );
            reg.register(enemyEntry);
            WarfrontStore.OutpostWarState opSt = new WarfrontStore.OutpostWarState(opId, WarfrontStore.Faction.ENEMY, 1, 40);
            ws.putOutpost(opSt);
            try {
                // Stamp enemy template blocks first
                var enemyEdits = com.starfall.bastion.building.NbtBlueprintCache.expandTemplateToEdits(
                        "outposts/enemy_universal_t1", ox, oy, oz, 0, bcfg);
                com.starfall.bastion.building.ChunkSectionBatchWriter.applyBatch(ow, enemyEdits, 0, enemyEdits.size(), Long.MAX_VALUE, bcfg);
                Map<BlockPos, String> enemySnap = new LinkedHashMap<>();
                for (var ed : enemyEdits) {
                    if (!ed.state().isAir() && ed.y() >= oy + 1 && ed.y() <= oy + 10) {
                        enemySnap.put(new BlockPos(ed.x(), ed.y(), ed.z()),
                                net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(ed.state().getBlock()).toString());
                    }
                }
                // Flip ownership to FRIENDLY and drain swap job for opId
                OutpostContestAndContractService.flipOutpostOwnership(srv, ow, data, opSt, WarfrontStore.Faction.FRIENDLY);
                sched.drainMatchingImmediate(ow, data, bcfg, j -> opId.equals(j.structureId));
                StructureRegistry.StructureEntry afterEntry = reg.get(opId);
                boolean bpSwapped = afterEntry != null
                        && afterEntry.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                        && "outposts/friendly_universal_t1".equals(afterEntry.blueprintId())
                        && afterEntry.materialized();
                int changedBlocks = 0;
                for (var me : enemySnap.entrySet()) {
                    String nowId = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(ow.getBlockState(me.getKey()).getBlock()).toString();
                    if (!nowId.equals(me.getValue())) changedBlocks++;
                }
                // Also verify reverse flip restores enemy blueprint ID
                OutpostContestAndContractService.flipOutpostOwnership(srv, ow, data, opSt, WarfrontStore.Faction.ENEMY);
                sched.drainMatchingImmediate(ow, data, bcfg, j -> opId.equals(j.structureId));
                StructureRegistry.StructureEntry revEntry = reg.get(opId);
                boolean revOk = revEntry != null
                        && revEntry.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY
                        && "outposts/enemy_universal_t1".equals(revEntry.blueprintId())
                        && revEntry.materialized();
                r.check("rc7_outpost_capture_visual_blueprint_swap",
                        bpSwapped && changedBlocks >= 50 && revOk,
                        String.format(Locale.ROOT, "bpSwapped=%s changedBlocks=%d revOk=%s", bpSwapped, changedBlocks, revOk));
            } finally {
                sched.cancelCategoryForStructure(com.starfall.bastion.building.SlicedBuildScheduler.JobCategory.SLOT_UPGRADE, opId);
                for (int y = oy; y <= oy + 18; y++) {
                    for (int z = oz - 2; z <= oz + 50; z++) {
                        for (int x = ox - 2; x <= ox + 50; x++) {
                            BlockPos bp = new BlockPos(x, y, z);
                            if (ow.getChunkSource().getChunkNow(x >> 4, z >> 4) != null && !ow.getBlockState(bp).isAir()) {
                                ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 2);
                            }
                        }
                    }
                }
                ws.removeOutpost(opId);
                data.getLogisticsStore().removeOutpost(opId);
                reg.remove(opId);
            }
        } catch (Throwable t) {
            r.check("rc7_outpost_capture_visual_blueprint_swap", false, t.toString());
        }

        // 22. RC7: Tunnel roof guard prevents snapping soldiers to mountain peaks & unhittable roof enemy is ignored
        try {
            WarfrontStore ws = data.getWarfrontStore();
            SiteAnchor hq = data.getHqAnchor();
            int tx = hq.x() + 18;
            int ty = hq.y() + 26;
            int tz = hq.z() + 18;
            // Build a 14m sealed stone tunnel: floor=ty-1, walkable=ty..ty+2, solid roof=ty+3..ty+12
            for (int x = tx - 2; x <= tx + 14; x++) {
                for (int z = tz - 4; z <= tz + 4; z++) {
                    ow.setBlock(new BlockPos(x, ty - 1, z), Blocks.STONE.defaultBlockState(), 2);
                    for (int y = ty; y <= ty + 2; y++) {
                        boolean wall = (z <= tz - 2 || z >= tz + 2);
                        ow.setBlock(new BlockPos(x, y, z), wall ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState(), 2);
                    }
                    for (int y = ty + 3; y <= ty + 12; y++) {
                        ow.setBlock(new BlockPos(x, y, z), Blocks.STONE.defaultBlockState(), 2);
                    }
                }
            }
            double floorY = WarfrontSquadAiService.resolveWalkableGroundY(ow, tx + 4, tz, ty);
            // Rock wall column directly adjacent inside tunnel MUST NOT jump to y=ty+13!
            double wallColY = WarfrontSquadAiService.resolveWalkableGroundY(ow, tx + 4, tz - 3, ty);
            boolean floorOk = Math.abs(floorY - ty) < 0.2;
            boolean noRoofJump = wallColY <= ty + 3.0;

            java.util.Set<String> before = new java.util.HashSet<>();
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) before.add(u.id);
            WarfrontSquadAiService.spawnFriendlySquad(ow, data, List.of("rifleman"), tx + 2.5, ty, tz + 0.5, "hq", false);
            String fId = "";
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!before.contains(u.id)) fId = u.id;
            }
            before.clear();
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) before.add(u.id);
            WarfrontSquadAiService.spawnEnemySquad(ow, data, List.of("rifleman"), tx + 5.5, ty + 13.0, tz + 0.5, "hq", "rc7_roof", false, false, false);
            String eId = "";
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!before.contains(u.id)) eId = u.id;
            }
            try {
                WarfrontStore.SquadUnitRecord fRec = ws.getUnit(fId);
                WarfrontStore.SquadUnitRecord eRec = ws.getUnit(eId);
                if (fRec != null) {
                    fRec.isBloodMoonUnit = true;
                    Entity fe = WarfrontSquadAiService.findEntity(ow, fRec.entityUuid);
                    if (fe != null) fe.teleportTo(tx + 2.5, ty, tz + 0.5);
                }
                if (eRec != null) {
                    eRec.isBloodMoonUnit = true;
                    eRec.y = ty + 13.0;
                    Entity ee = WarfrontSquadAiService.findEntity(ow, eRec.entityUuid);
                    if (ee != null) ee.teleportTo(tx + 5.5, ty + 13.0, tz + 0.5);
                }
                int stride = Math.max(1, StarfallConfig.get().warfront().aiTickSliceStride());
                for (int t = 0; t < stride * 3; t++) {
                    WarfrontSquadAiService.tick(srv, ow, data, 900 + t, false);
                }
                Entity fe = fRec != null ? WarfrontSquadAiService.findEntity(ow, fRec.entityUuid) : null;
                Entity ee = eRec != null ? WarfrontSquadAiService.findEntity(ow, eRec.entityUuid) : null;
                boolean roofBlocked = fe != null && ee != null
                        && Double.isNaN(com.starfall.bastion.companion.CompanionAiService.resolveCleanBallisticAimY(ow, fe, ee, false, 3.2f));
                boolean friendlyStayedInTunnel = fe != null && fe.getY() <= ty + 2.5;
                r.check("rc7_tunnel_roof_guard_and_unhittable_cliff_unlock",
                        floorOk && noRoofJump && roofBlocked && friendlyStayedInTunnel,
                        String.format(Locale.ROOT, "floorY=%.1f wallColY=%.1f roofBlocked=%s stayedInTunnel=%s",
                                floorY, wallColY, roofBlocked, friendlyStayedInTunnel));
            } finally {
                for (String id : List.of(fId, eId)) {
                    WarfrontStore.SquadUnitRecord u = ws.getUnit(id);
                    if (u != null) {
                        WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                        ws.removeUnit(id);
                    }
                }
                for (int x = tx - 2; x <= tx + 14; x++) {
                    for (int z = tz - 4; z <= tz + 4; z++) {
                        for (int y = ty - 1; y <= ty + 12; y++) {
                            ow.setBlock(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            r.check("rc7_tunnel_roof_guard_and_unhittable_cliff_unlock", false, t.toString());
        }

        // 23. RC7: Off-screen highway enemy reinforcement spawn selection (>= 154m & road-connected)
        try {
            StructureRegistry reg = data.getStructureRegistry();
            SiteAnchor hq = data.getHqAnchor();
            StructureRegistry.StructureEntry enemyOp = null;
            for (StructureRegistry.StructureEntry se : reg.all()) {
                if (se.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                    enemyOp = se;
                    break;
                }
            }
            if (enemyOp == null) {
                r.check("rc7_offscreen_highway_reinforcement_spawn", false, "no OUTPOST_ENEMY found");
            } else {
                var sp = WarfrontSquadAiService.resolveOffscreenEnemyHighwaySpawn(ow, data, enemyOp, hq.x(), hq.z());
                var graph = com.starfall.bastion.logistics.SupplyConvoyManager.getRoadGraph(data);
                double ecx = (enemyOp.minX() + enemyOp.maxX()) * 0.5 + 0.5;
                double ecz = (enemyOp.minZ() + enemyOp.maxZ()) * 0.5 + 0.5;
                var rr = graph.findRoute(sp.x(), sp.z(), ecx, ecz, java.util.Set.of(), StarfallConfig.get().logistics(), 110.0, null);
                r.check("rc7_offscreen_highway_reinforcement_spawn",
                        sp.offscreenValid() && rr.reachable(),
                        String.format(Locale.ROOT, "op=%s spawn=(%.1f,%.1f,%.1f) offscreen=%s routeReachable=%s",
                                enemyOp.id(), sp.x(), sp.y(), sp.z(), sp.offscreenValid(), rr.reachable()));
            }
        } catch (Throwable t) {
            r.check("rc7_offscreen_highway_reinforcement_spawn", false, t.toString());
        }

        // 24. RC8: Enemy shuttle retreat runs across real server ticks in ActiveRun step 27 (no Thread.sleep!)

        // 25. RC8: Pond water bed rejected as dry headroom (bridge stays dry) & opposite-side perimeter sweep
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            StructureRegistry reg = data.getStructureRegistry();
            int bx = hq.x() + 42;
            int by = hq.y() + 26;
            int bz = hq.z() + 42;
            var bottomSlab = Blocks.STONE_SLAB.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.SlabBlock.TYPE, net.minecraft.world.level.block.state.properties.SlabType.BOTTOM);
            // Build 3m-wide bottom-slab bridge (z = bz-1..bz+1) over 2-block-deep pond (z = bz-4..bz+4)
            for (int x = bx - 2; x <= bx + 4; x++) {
                for (int z = bz - 4; z <= bz + 4; z++) {
                    ow.setBlock(new BlockPos(x, by - 2, z), Blocks.STONE.defaultBlockState(), 2);
                    if (z >= bz - 1 && z <= bz + 1) {
                        ow.setBlock(new BlockPos(x, by - 1, z), Blocks.STONE.defaultBlockState(), 2);
                        ow.setBlock(new BlockPos(x, by, z), bottomSlab, 2);
                    } else {
                        ow.setBlock(new BlockPos(x, by - 1, z), Blocks.WATER.defaultBlockState(), 2);
                        ow.setBlock(new BlockPos(x, by, z), Blocks.WATER.defaultBlockState(), 2);
                    }
                    ow.setBlock(new BlockPos(x, by + 1, z), Blocks.AIR.defaultBlockState(), 2);
                    ow.setBlock(new BlockPos(x, by + 2, z), Blocks.AIR.defaultBlockState(), 2);
                }
            }
            String opId = "rc8_sweep_op";
            int ocx = hq.x() + 500;
            int ocz = hq.z() + 500;
            StructureRegistry.StructureEntry sweepOp = new StructureRegistry.StructureEntry(
                    opId, StructureRegistry.StructureKind.OUTPOST_FRIENDLY, "outposts/friendly_universal_t1",
                    "", 1, 1, ocx - 24, by, ocz - 24, 0,
                    ocx - 24, by, ocz - 24, ocx + 24, by + 14, ocz + 24,
                    ocx - 24, ocz - 24, ocx + 24, ocz + 24,
                    StructureRegistry.BuildState.COMPLETED, StructureRegistry.ConstructionMode.INSTANT_SLICED,
                    100, 100, true, 1, List.of(), 0
            );
            reg.register(sweepOp);
            WarfrontStore.SquadUnitRecord defRec = new WarfrontStore.SquadUnitRecord("rc8_def_test");
            defRec.faction = WarfrontStore.Faction.FRIENDLY;
            defRec.alive = true;
            defRec.x = ocx + 0.5;
            defRec.z = ocz + 0.5 - 20.0;
            defRec.slotIndex = 0;
            WarfrontStore.SquadUnitRecord atkRec = new WarfrontStore.SquadUnitRecord("rc8_atk_test");
            atkRec.faction = WarfrontStore.Faction.ENEMY;
            atkRec.alive = true;
            atkRec.x = ocx + 0.5;
            atkRec.z = ocz + 0.5 + 20.0;
            ws.putUnit(defRec);
            ws.putUnit(atkRec);
            try {
                double[] clamped = WarfrontSquadAiService.clampOffsetToWalkableFloor(ow, bx + 1.5, by + 0.5, bz + 0.5, 0.0, 2.4);
                boolean stayedOnDryBridge = clamped[1] >= by + 0.4 && Math.abs(clamped[2] - (bz + 0.5)) < 1.8;
                // Non-tautological pond rejection checks: direct headroom & column scan MUST reject water bed,
                // and resolveWalkableGroundY at refY=by MUST return fallback by (neither bed by-1 nor water surface by+1)
                boolean headroomRejected = !WarfrontSquadAiService.hasWalkableHeadroom(ow, bx + 1, by - 1, bz + 3);
                double scanPond = WarfrontSquadAiService.scanLocalWalkableColumnY(ow, bx + 1, bz + 3, by - 1, 3, 6);
                boolean scanRejected = Double.isNaN(scanPond);
                double pondY = WarfrontSquadAiService.resolveWalkableGroundY(ow, bx + 1, bz + 3, by);
                boolean pondFallbackSafe = Math.abs(pondY - by) < 0.01;
                defRec.isGarrison = false;
                double[] sweep = WarfrontSquadAiService.findOpposingPerimeterSweepPoint(ow, data, defRec, defRec.x, defRec.z, sweepOp);
                double sweepR = sweep != null ? Math.hypot(sweep[0] - (ocx + 0.5), sweep[1] - (ocz + 0.5)) : 0.0;
                boolean sweepMovedSouth = sweep != null && sweep[1] > defRec.z + 1.0 && sweepR >= 18.5 && sweepR <= 22.5;
                r.check("rc8_bridge_pond_headroom_and_perimeter_sweep",
                        stayedOnDryBridge && headroomRejected && scanRejected && pondFallbackSafe && sweepMovedSouth,
                        String.format(Locale.ROOT, "bridgeY=%.2f(base=%d) bridgeZ=%.2f(center=%.1f) dryOk=%s headRej=%s scanNaN=%s pondY=%.2f(ok=%s) sweepZ=%.2f(defZ=%.1f r=%.2f) sweepOk=%s",
                                clamped[1], by, clamped[2], bz + 0.5, stayedOnDryBridge, headroomRejected, scanRejected, pondY, pondFallbackSafe,
                                sweep != null ? sweep[1] : Double.NaN, defRec.z, sweepR, sweepMovedSouth));
            } finally {
                ws.removeUnit(defRec.id);
                ws.removeUnit(atkRec.id);
                reg.remove(opId);
                for (int x = bx - 2; x <= bx + 4; x++) {
                    for (int z = bz - 4; z <= bz + 4; z++) {
                        for (int y = by - 2; y <= by + 2; y++) {
                            ow.setBlock(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 2);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            r.check("rc8_bridge_pond_headroom_and_perimeter_sweep", false, t.toString());
        }

        // 26. RC9: Spectator & Creative cameras materialize squads/vehicles while excluded from combat targeting
        try {
            SiteAnchor hq = data.getHqAnchor();
            FakePlayer fp = FakePlayerFactory.get(ow, new GameProfile(UUID.randomUUID(), "rc9_spec_probe"));
            fp.setPos(hq.x() + 10.5, hq.y() + 1.0, hq.z() + 10.5);
            fp.setGameMode(GameType.SPECTATOR);
            boolean specObs = WarfrontSquadAiService.isOverworldObserver(fp, ow);
            double specD2 = WarfrontSquadAiService.computeMinObserverDistSq(ow, List.of(fp), hq.x() + 30.5, hq.z() + 10.5);
            boolean specUntargeted = !WarfrontSquadAiService.isValidOpponent(fp, false)
                    && !WarfrontSquadAiService.isValidOpponent(fp, true);

            fp.setGameMode(GameType.CREATIVE);
            boolean creaObs = WarfrontSquadAiService.isOverworldObserver(fp, ow);
            boolean creaUntargeted = !WarfrontSquadAiService.isValidOpponent(fp, false)
                    && !WarfrontSquadAiService.isValidOpponent(fp, true);

            fp.setGameMode(GameType.SURVIVAL);
            boolean survObs = WarfrontSquadAiService.isOverworldObserver(fp, ow);
            boolean survTargetableByEnemy = WarfrontSquadAiService.isValidOpponent(fp, false)
                    && !WarfrontSquadAiService.isValidOpponent(fp, true);

            boolean ok = specObs && Math.abs(specD2 - 400.0) < 1.0 && specUntargeted
                    && creaObs && creaUntargeted && survObs && survTargetableByEnemy;
            r.check("rc9_spectator_observer_materializes_and_untargeted", ok,
                    String.format(Locale.ROOT, "specObs=%s specD2=%.1f specSafe=%s creaObs=%s creaSafe=%s survObs=%s survTgt=%s",
                            specObs, specD2, specUntargeted, creaObs, creaUntargeted, survObs, survTargetableByEnemy));
        } catch (Throwable t) {
            r.check("rc9_spectator_observer_materializes_and_untargeted", false, t.toString());
        }
    }

    private static void setupRc8EnemyShuttleRetreatTest(ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry enemyOp = null;
        for (StructureRegistry.StructureEntry se : reg.all()) {
            if (se.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
                enemyOp = se;
                break;
            }
        }
        if (enemyOp == null) {
            r.rc8ApcId = "";
            return;
        }
        r.rc8OpId = enemyOp.id();
        r.rc8OpCx = (enemyOp.minX() + enemyOp.maxX()) * 0.5 + 0.5;
        r.rc8OpCz = (enemyOp.minZ() + enemyOp.maxZ()) * 0.5 + 0.5;
        double sx = r.rc8OpCx + 21.0;
        double sy = enemyOp.originY() + 1.0;
        double sz = r.rc8OpCz;
        String apcId = WarfrontSquadAiService.spawnShuttleWithSquad(
                ow, data, WarfrontStore.Faction.ENEMY,
                WarfrontSquadAiService.pickEnemyShuttleEntityId(false),
                List.of("rifleman", "heavy"),
                sx, sy, sz, 0.0f,
                enemyOp.id(), enemyOp.id(), "", false, true, enemyOp.id());
        r.rc8ApcId = apcId != null ? apcId : "";
        WarfrontStore.SquadUnitRecord apc = apcId != null ? ws.getUnit(apcId) : null;
        if (apc != null) {
            r.rc8SquadIds.add(apc.squadId);
        }
        // Virtual friendly scout 80m away (< 260m) prevents premature garrison recycle on headless 0-player server
        WarfrontStore.SquadUnitRecord scout = new WarfrontStore.SquadUnitRecord("rc8_scout_keep");
        scout.faction = WarfrontStore.Faction.FRIENDLY;
        scout.alive = true;
        scout.virtualized = true;
        scout.x = r.rc8OpCx + 80.0;
        scout.y = sy;
        scout.z = r.rc8OpCz;
        ws.putUnit(scout);
        r.rc8ScoutId = scout.id;
    }

    private static void finishRc8EnemyShuttleRetreatTest(ServerLevel ow, CampaignSavedData data, ActiveRun r, boolean doneHint) {
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord apc = !r.rc8ApcId.isEmpty() ? ws.getUnit(r.rc8ApcId) : null;
        try {
            if (apc == null) {
                r.check("rc8_enemy_shuttle_retreats_offscreen_not_parked", false, "apc missing or no OUTPOST_ENEMY");
                return;
            }
            double movedDist = Math.hypot(apc.x - r.rc8StartX, apc.z - r.rc8StartZ);
            double endDistOp = Math.hypot(apc.x - r.rc8OpCx, apc.z - r.rc8OpCz);
            boolean movedAway = apc.alive && movedDist >= 3.0 && endDistOp >= r.rc8StartDistOp + 1.5;
            r.check("rc8_enemy_shuttle_retreats_offscreen_not_parked",
                    doneHint && r.rc8Returned && r.rc8GoalDistOp >= 80.0 && movedAway,
                    String.format(Locale.ROOT, "ret=%s goalDistOp=%.1f moved=%.2f startDistOp=%.1f endDistOp=%.1f virt=%s maxSpd=%.3f ticks=%d alive=%s",
                            r.rc8Returned, r.rc8GoalDistOp, movedDist, r.rc8StartDistOp, endDistOp, apc.virtualized, r.rc8MaxSpd, r.waitTicks, apc.alive));
        } finally {
            if (!r.rc8ScoutId.isEmpty()) ws.removeUnit(r.rc8ScoutId);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
                if ((!r.rc8ApcId.isEmpty() && r.rc8ApcId.equals(u.id)) || r.rc8SquadIds.contains(u.squadId)) {
                    WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                    ws.removeUnit(u.id);
                }
            }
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

    private static void setupRealGunfireTest(ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            // Clear small open sky corridor above HQ so gunfire test has clean LOS
            int gx = hq.x() + 8;
            int gy = hq.y() + 18;
            int gz = hq.z();
            for (int x = gx - 4; x <= gx + 14; x++) {
                for (int z = gz - 5; z <= gz + 5; z++) {
                    ow.setBlock(new net.minecraft.core.BlockPos(x, gy - 1, z),
                            net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), 2);
                    for (int y = gy; y <= gy + 3; y++) {
                        ow.setBlock(new net.minecraft.core.BlockPos(x, y, z),
                                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
            java.util.Set<String> before = new java.util.HashSet<>();
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) before.add(u.id);
            WarfrontSquadAiService.spawnFriendlySquad(ow, data, List.of("rifleman", "rifleman"), gx, gy, gz, "hq", false);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!before.contains(u.id)) {
                    if (r.dmgShooterId.isEmpty()) r.dmgShooterId = u.id;
                    else if (r.dmgAllyId.isEmpty()) r.dmgAllyId = u.id;
                }
            }
            before.clear();
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) before.add(u.id);
            WarfrontSquadAiService.spawnEnemySquad(ow, data, List.of("rifleman"), gx + 8, gy, gz, "hq", "gunfire_test", false, false, false);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!before.contains(u.id)) r.dmgEnemyId = u.id;
            }
            WarfrontStore.SquadUnitRecord sRec = ws.getUnit(r.dmgShooterId);
            WarfrontStore.SquadUnitRecord aRec = ws.getUnit(r.dmgAllyId);
            WarfrontStore.SquadUnitRecord eRec = ws.getUnit(r.dmgEnemyId);
            if (sRec != null) {
                sRec.isBloodMoonUnit = true;
                Entity se = WarfrontSquadAiService.findEntity(ow, sRec.entityUuid);
                if (se != null) se.teleportTo(gx + 0.5, gy, gz + 0.5);
            }
            if (aRec != null) {
                aRec.isBloodMoonUnit = true;
                Entity ae = WarfrontSquadAiService.findEntity(ow, aRec.entityUuid);
                if (ae != null) ae.teleportTo(gx + 0.5, gy, gz + 3.5);
                if (ae instanceof net.minecraft.world.entity.LivingEntity le) r.dmgAllyStartHp = le.getHealth();
            }
            if (eRec != null) {
                eRec.isBloodMoonUnit = true;
                Entity ee = WarfrontSquadAiService.findEntity(ow, eRec.entityUuid);
                if (ee != null) ee.teleportTo(gx + 8.5, gy, gz + 0.5);
                if (ee instanceof net.minecraft.world.entity.LivingEntity le) r.dmgEnemyStartHp = le.getHealth();
            }
        } catch (Throwable t) {
            r.check("easynpc_real_gunfire_damage", false, "setup err: " + t);
        }
    }

    private static void fireGunfireTestVolley(ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord sRec = ws.getUnit(r.dmgShooterId);
        WarfrontStore.SquadUnitRecord aRec = ws.getUnit(r.dmgAllyId);
        WarfrontStore.SquadUnitRecord eRec = ws.getUnit(r.dmgEnemyId);
        Entity se = sRec != null ? WarfrontSquadAiService.findEntity(ow, sRec.entityUuid) : null;
        Entity ae = aRec != null ? WarfrontSquadAiService.findEntity(ow, aRec.entityUuid) : null;
        Entity ee = eRec != null ? WarfrontSquadAiService.findEntity(ow, eRec.entityUuid) : null;
        if (se instanceof net.minecraft.world.entity.Mob sm) {
            if (ee != null) {
                com.starfall.bastion.companion.CompanionAiService.fireTaCZBulletFaction(
                        ow, sm, ee, "tacz:m4a1", "tacz:556x45", 12.0f, 3.0f, 0.0f, 48.0, false, false, 0.0, 0.0f, true);
            }
            if (ae != null) {
                com.starfall.bastion.companion.CompanionAiService.fireTaCZBulletFaction(
                        ow, sm, ae, "tacz:m4a1", "tacz:556x45", 12.0f, 3.0f, 0.0f, 48.0, false, false, 0.0, 0.0f, true);
            }
        }
    }

    private static void finishGunfireTest(ServerLevel ow, CampaignSavedData data, ActiveRun r, boolean enemyHurt) {
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord aRec = ws.getUnit(r.dmgAllyId);
        float allyEndHp = r.dmgAllyStartHp;
        if (aRec != null) {
            Entity ae = WarfrontSquadAiService.findEntity(ow, aRec.entityUuid);
            if (ae instanceof net.minecraft.world.entity.LivingEntity le) allyEndHp = le.getHealth();
        }
        WarfrontStore.SquadUnitRecord eRec = ws.getUnit(r.dmgEnemyId);
        float enemyEndHp = 0.0f;
        if (eRec != null) {
            Entity ee = WarfrontSquadAiService.findEntity(ow, eRec.entityUuid);
            if (ee instanceof net.minecraft.world.entity.LivingEntity le) enemyEndHp = le.getHealth();
        }
        boolean ffZero = Math.abs(allyEndHp - r.dmgAllyStartHp) < 0.1f;
        r.check("easynpc_real_gunfire_damage", enemyHurt && ffZero,
                String.format(Locale.ROOT, "enemyHp=%.1f->%.1f(virt=%s,alive=%s) allyHp=%.1f->%.1f ffZero=%s",
                        r.dmgEnemyStartHp, enemyEndHp,
                        eRec != null ? eRec.virtualized : "dead",
                        eRec != null ? eRec.alive : "removed",
                        r.dmgAllyStartHp, allyEndHp, ffZero));
        // Clean up temporary sky platform & test entities
        for (String id : List.of(r.dmgShooterId, r.dmgAllyId, r.dmgEnemyId)) {
            WarfrontStore.SquadUnitRecord u = ws.getUnit(id);
            if (u != null) {
                WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                ws.removeUnit(id);
            }
        }
        SiteAnchor hq = data.getHqAnchor();
        int gx = hq.x() + 8;
        int gy = hq.y() + 18;
        int gz = hq.z();
        for (int x = gx - 4; x <= gx + 14; x++) {
            for (int z = gz - 5; z <= gz + 5; z++) {
                ow.setBlock(new net.minecraft.core.BlockPos(x, gy - 1, z),
                        net.minecraft.world.level.block.Blocks.AIR.defaultBlockState(), 2);
            }
        }
    }

    private static void setupSandbagLosCombatTest(ServerLevel ow, CampaignSavedData data, ActiveRun r) {
        try {
            SiteAnchor hq = data.getHqAnchor();
            WarfrontStore ws = data.getWarfrontStore();
            r.sbGx = hq.x() + 8;
            r.sbGy = hq.y() + 24;
            r.sbGz = hq.z();
            for (int x = r.sbGx - 4; x <= r.sbGx + 14; x++) {
                for (int z = r.sbGz - 4; z <= r.sbGz + 4; z++) {
                    ow.setBlock(new BlockPos(x, r.sbGy - 1, z), Blocks.STONE.defaultBlockState(), 2);
                    for (int y = r.sbGy; y <= r.sbGy + 3; y++) {
                        ow.setBlock(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState(), 2);
                    }
                }
            }
            // Place a 1-block-high (1.0m) sandbag wall between opposing soldiers at x = sbGx + 4
            for (int z = r.sbGz - 3; z <= r.sbGz + 3; z++) {
                ow.setBlock(new BlockPos(r.sbGx + 4, r.sbGy, z), Blocks.SANDSTONE.defaultBlockState(), 2);
            }
            java.util.Set<String> before = new java.util.HashSet<>();
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) before.add(u.id);
            WarfrontSquadAiService.spawnFriendlySquad(ow, data, List.of("rifleman"), r.sbGx, r.sbGy, r.sbGz, "hq", false);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!before.contains(u.id)) r.sbFriendlyId = u.id;
            }
            before.clear();
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) before.add(u.id);
            WarfrontSquadAiService.spawnEnemySquad(ow, data, List.of("rifleman"), r.sbGx + 8, r.sbGy, r.sbGz, "hq", "sandbag_test", false, false, false);
            for (WarfrontStore.SquadUnitRecord u : ws.allUnits()) {
                if (!before.contains(u.id)) r.sbEnemyId = u.id;
            }
            WarfrontStore.SquadUnitRecord fRec = ws.getUnit(r.sbFriendlyId);
            WarfrontStore.SquadUnitRecord eRec = ws.getUnit(r.sbEnemyId);
            if (fRec != null) {
                fRec.isBloodMoonUnit = true;
                Entity fe = WarfrontSquadAiService.findEntity(ow, fRec.entityUuid);
                if (fe != null) fe.teleportTo(r.sbGx + 0.5, r.sbGy, r.sbGz + 0.5);
                if (fe instanceof net.minecraft.world.entity.LivingEntity le) r.sbFriendlyStartHp = le.getHealth();
            }
            if (eRec != null) {
                eRec.isBloodMoonUnit = true;
                Entity ee = WarfrontSquadAiService.findEntity(ow, eRec.entityUuid);
                if (ee != null) ee.teleportTo(r.sbGx + 8.5, r.sbGy, r.sbGz + 0.5);
                if (ee instanceof net.minecraft.world.entity.LivingEntity le) r.sbEnemyStartHp = le.getHealth();
            }
        } catch (Throwable t) {
            r.check("rc4_sandbag_low_wall_los_and_gunfire", false, "setup err: " + t);
        }
    }

    private static void finishSandbagLosCombatTest(
            ServerLevel ow, CampaignSavedData data, ActiveRun r, boolean anyDamage, boolean eHurt, boolean fHurt
    ) {
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.SquadUnitRecord fRec = ws.getUnit(r.sbFriendlyId);
        WarfrontStore.SquadUnitRecord eRec = ws.getUnit(r.sbEnemyId);
        float fEnd = fRec != null && WarfrontSquadAiService.findEntity(ow, fRec.entityUuid) instanceof net.minecraft.world.entity.LivingEntity fl ? fl.getHealth() : 0.0f;
        float eEnd = eRec != null && WarfrontSquadAiService.findEntity(ow, eRec.entityUuid) instanceof net.minecraft.world.entity.LivingEntity el ? el.getHealth() : 0.0f;
        r.check("rc4_sandbag_low_wall_los_and_gunfire", anyDamage,
                String.format(Locale.ROOT, "ticks=%d fHp=%.1f->%.1f(hurt=%s) eHp=%.1f->%.1f(hurt=%s)",
                        r.waitTicks, r.sbFriendlyStartHp, fEnd, fHurt, r.sbEnemyStartHp, eEnd, eHurt));
        for (String id : List.of(r.sbFriendlyId, r.sbEnemyId)) {
            WarfrontStore.SquadUnitRecord u = ws.getUnit(id);
            if (u != null) {
                WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                ws.removeUnit(id);
            }
        }
        for (int x = r.sbGx - 4; x <= r.sbGx + 14; x++) {
            for (int z = r.sbGz - 4; z <= r.sbGz + 4; z++) {
                ow.setBlock(new BlockPos(x, r.sbGy - 1, z), Blocks.AIR.defaultBlockState(), 2);
                ow.setBlock(new BlockPos(x, r.sbGy, z), Blocks.AIR.defaultBlockState(), 2);
            }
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
