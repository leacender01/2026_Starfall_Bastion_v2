package com.starfall.bastion.building;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.SitePlanner;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.level.BlockEvent;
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
import java.util.UUID;

/**
 * Isolated NeoForge real-world self-test driver for Phase 1 (/starfall selftest phase1 <stage>).
 */
public final class Phase1WorldSelftest {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallPhase1Selftest");

    private enum PhaseState {
        WAIT_HQ_BUILD,
        WAIT_DAWN_RESTORE
    }

    private static final class PendingRun {
        final CommandSourceStack src;
        final String stage;
        final TerrainMode mode;
        final List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;
        PhaseState state = PhaseState.WAIT_HQ_BUILD;
        int ticksWaited = 0;

        BlockPos damagedWallPos;
        BlockState expectedWallState;
        BlockPos postDawnAddedPos;
        String upgradedRoadId;
        int armsPreOx, armsPreOy, armsPreOz;
        int armsPreMinX, armsPreMinY, armsPreMinZ, armsPreMaxX, armsPreMaxY, armsPreMaxZ;

        PendingRun(CommandSourceStack src, String stage, TerrainMode mode) {
            this.src = src;
            this.stage = stage;
            this.mode = mode;
        }
    }

    private static PendingRun ACTIVE = null;

    private Phase1WorldSelftest() {}

    public static int start(CommandSourceStack src, String stage) {
        MinecraftServer srv = src.getServer();
        ServerLevel ow = srv.overworld();

        if ("part2".equalsIgnoreCase(stage)) {
            List<Map<String, Object>> checks = new ArrayList<>();
            boolean ok = runCheck(checks, "cold_restart_structure_persistence", () -> verifyPart2ColdRestart(srv, ow));
            return finishReport(src, srv, "part2", checks, ok);
        }

        TerrainMode mode;
        if ("part1".equalsIgnoreCase(stage)) {
            mode = TerrainMode.PLAINS;
        } else if ("mountain".equalsIgnoreCase(stage)) {
            mode = TerrainMode.MOUNTAIN;
        } else if ("sea".equalsIgnoreCase(stage)) {
            mode = TerrainMode.SEA;
        } else {
            src.sendFailure(Component.literal("Unknown phase1 selftest stage: " + stage));
            return 0;
        }

        var r1 = CoreCampaignManager.rerollSite(srv, mode);
        if (r1.ok() && "part1".equalsIgnoreCase(stage)) {
            CampaignSavedData stagingData = CampaignSavedData.get(ow);
            if (BuildingEngineManager.shouldResumeInitialPlanning(
                    stagingData.getPhase(),
                    stagingData.getStructureRegistry().getHqState(),
                    stagingData.getHqAnchor(),
                    stagingData.getCitadelAnchor())) {
                throw new AssertionError("shouldResumeInitialPlanning must be false during STAGING");
            }
            BuildingEngineManager.onServerStarted(new net.neoforged.neoforge.event.server.ServerStartedEvent(srv));
            if (BuildingEngineManager.getScheduler().pendingJobCount() != 0) {
                throw new AssertionError("BuildingEngineManager.onServerStarted queued HQ build while in STAGING");
            }
        }
        var r2 = CoreCampaignManager.confirmSite(srv);
        if (!r1.ok() || !r2.ok()) {
            List<Map<String, Object>> checks = new ArrayList<>();
            Map<String, Object> fail = new LinkedHashMap<>();
            fail.put("name", "site_setup");
            fail.put("ok", false);
            fail.put("error", "reroll/confirm failed: " + r1.message() + " / " + r2.message());
            checks.add(fail);
            return finishReport(src, srv, stage, checks, false);
        }

        ACTIVE = new PendingRun(src, stage, mode);
        return 1;
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        PendingRun run = ACTIVE;
        if (run == null) return;
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        SlicedBuildScheduler sched = BuildingEngineManager.getScheduler();
        run.ticksWaited++;

        if (run.state == PhaseState.WAIT_HQ_BUILD) {
            StructureRegistry.HqCompoundState hqs = data.getStructureRegistry().getHqState();
            boolean done = hqs != null && hqs.hqBuildComplete() && !sched.hasCategory(SlicedBuildScheduler.JobCategory.HQ_BUILD);
            if (!done) {
                if (run.ticksWaited < 4000) return;
                ACTIVE = null;
                Map<String, Object> timeoutErr = new LinkedHashMap<>();
                timeoutErr.put("name", "hq_sliced_build_completion");
                timeoutErr.put("ok", false);
                timeoutErr.put("error", "HQ sliced build did not finish within 4000 ticks (placed="
                        + (hqs != null ? hqs.placedHqBlocks() + "/" + hqs.totalHqBlocks() : "null") + ")");
                run.checks.add(timeoutErr);
                run.allPass = false;
                finishReport(run.src, srv, run.stage, run.checks, false);
                return;
            }

            if ("part1".equalsIgnoreCase(run.stage)) {
                run.allPass &= runCheck(run.checks, "sliced_tick_budget", () -> verifyTickBudget(sched));
                run.allPass &= runCheck(run.checks, "hq_layout_slots_and_seal", () -> verifyHqLayoutAndSeal(ow, data, run.mode));
                run.allPass &= runCheck(run.checks, "thin_crust_y48_bedrock_guard", () -> verifyBedrockAndCrust(ow, data));
                run.allPass &= runCheck(run.checks, "dual_track_reload_and_atomic_guard", () -> verifyDualTrackReload(srv));
                run.allPass &= runCheck(run.checks, "slot_upgrade_t0_to_t5_and_protection", () -> verifySlotUpgradeAndProtection(srv, ow, data));
                run.allPass &= runCheck(run.checks, "materialize_world_structures_and_roads", () -> verifyMaterializeWorldAndRoads(srv, ow, data));

                // Prepare Day 1 dawn snapshot -> mutate post-dawn -> trigger core_zero
                boolean setupDawnOk = runCheck(run.checks, "dawn_capture_and_core_zero_trigger", () -> setupDawnAndTriggerRollback(srv, ow, data, run));
                run.allPass &= setupDawnOk;
                if (setupDawnOk) {
                    run.state = PhaseState.WAIT_DAWN_RESTORE;
                    run.ticksWaited = 0;
                    return;
                }
                ACTIVE = null;
                finishReport(run.src, srv, run.stage, run.checks, run.allPass);
            } else {
                // MOUNTAIN or SEA verification
                run.allPass &= runCheck(run.checks, "sliced_tick_budget", () -> verifyTickBudget(sched));
                run.allPass &= runCheck(run.checks, "hq_layout_slots_and_seal", () -> verifyHqLayoutAndSeal(ow, data, run.mode));
                run.allPass &= runCheck(run.checks, "mode_specific_grading_and_bridge", () -> verifyModeSpecific(srv, ow, data, run.mode));
                run.allPass &= runCheck(run.checks, "thin_crust_y48_bedrock_guard", () -> verifyBedrockAndCrust(ow, data));
                ACTIVE = null;
                finishReport(run.src, srv, run.stage, run.checks, run.allPass);
            }
        } else if (run.state == PhaseState.WAIT_DAWN_RESTORE) {
            boolean done = data.getPendingDawnRestoreDay() == 0 && !sched.hasCategory(SlicedBuildScheduler.JobCategory.DAWN_RESTORE);
            if (!done) {
                if (run.ticksWaited < 600) return;
                ACTIVE = null;
                Map<String, Object> timeoutErr = new LinkedHashMap<>();
                timeoutErr.put("name", "core_zero_dawn_restore_hook");
                timeoutErr.put("ok", false);
                timeoutErr.put("error", "Dawn restore did not finish within 600 ticks");
                run.checks.add(timeoutErr);
                run.allPass = false;
                finishReport(run.src, srv, run.stage, run.checks, false);
                return;
            }
            ACTIVE = null;
            run.allPass &= runCheck(run.checks, "core_zero_dawn_restore_hook", () -> verifyDawnRestored(ow, data, run));
            finishReport(run.src, srv, run.stage, run.checks, run.allPass);
        }
    }

    private static String verifyTickBudget(SlicedBuildScheduler sched) {
        double p95 = sched.p95TickMs();
        double max = sched.maxTickMs();
        long blocks = sched.totalBlocksWritten();
        if (blocks <= 0) {
            throw new AssertionError("No blocks written by SlicedBuildScheduler");
        }
        if (p95 >= 3.0) {
            throw new AssertionError(String.format("SlicedBuildScheduler p95TickMs %.3fms exceeded 3.0ms budget (max=%.3fms)", p95, max));
        }
        return String.format("p95Ms=%.3f,maxMs=%.3f,blocks=%d,ticks=%d", p95, max, blocks, sched.totalBuildTicks());
    }

    private static String verifyHqLayoutAndSeal(ServerLevel ow, CampaignSavedData data, TerrainMode mode) {
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) {
            throw new AssertionError("HQ build not complete");
        }
        if (!hqs.wallSealPassed()) {
            throw new AssertionError("Perimeter wall flood-fill sealcheck failed!");
        }
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null || !ow.getBlockState(new BlockPos(hq.x(), hq.y(), hq.z())).is(StarfallRegistry.BASTION_CORE.get())) {
            throw new AssertionError("bastion_core missing at HQ anchor");
        }
        double dist = SitePlanner.horizontalDistance(hq.x(), hq.z(), data.getCitadelAnchor());
        int cMin = StarfallConfig.get().core().citadelMinDistance();
        int cMax = StarfallConfig.get().core().citadelMaxDistance();
        if (dist < cMin || dist > cMax) {
            throw new AssertionError("Citadel distance out of bounds [" + cMin + ".." + cMax + "]: " + dist);
        }

        int innerT0 = 0;
        int outerT1 = 0;
        int gates = 0;
        int bastions = 0;
        List<StructureRegistry.StructureEntry> hqSlots = new ArrayList<>();
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized()) continue;
            if (e.kind() == StructureRegistry.StructureKind.HQ_SLOT) {
                hqSlots.add(e);
                if (e.slotId().startsWith("S")) {
                    if (e.tier() == 1) outerT1++;
                } else {
                    if (e.tier() == 0) innerT0++;
                }
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_GATE) {
                gates++;
            } else if (e.kind() == StructureRegistry.StructureKind.HQ_BASTION) {
                bastions++;
                // Verify octagon bastion edges rest on solid foundation blocks (zero hovering)
                int bcx = (e.padMinX() + e.padMaxX()) / 2;
                int bcz = (e.padMinZ() + e.padMaxZ()) / 2;
                int floorY = Math.max(49, e.minY());
                int[][] probes = {{bcx + 8, bcz}, {bcx - 8, bcz}, {bcx, bcz + 8}, {bcx, bcz - 8}};
                for (int[] pz : probes) {
                    if (ow.getBlockState(new BlockPos(pz[0], floorY, pz[1])).isAir()
                            && ow.getBlockState(new BlockPos(pz[0], floorY - 1, pz[1])).isAir()) {
                        throw new AssertionError("Bastion " + e.id() + " edge hovering over air at (" + pz[0] + "," + floorY + "," + pz[1] + ")");
                    }
                }
            }
        }
        int minGap = Integer.MAX_VALUE;
        for (int i = 0; i < hqSlots.size(); i++) {
            var a = hqSlots.get(i);
            for (int j = i + 1; j < hqSlots.size(); j++) {
                var b = hqSlots.get(j);
                int gx = Math.max(0, Math.max(a.padMinX() - b.padMaxX(), b.padMinX() - a.padMaxX()) - 1);
                int gz = Math.max(0, Math.max(a.padMinZ() - b.padMaxZ(), b.padMinZ() - a.padMaxZ()) - 1);
                minGap = Math.min(minGap, Math.max(gx, gz));
            }
        }
        int reqMargin = StarfallConfig.get().buildings().hqScatter().slotMargin();
        if (minGap < reqMargin) {
            throw new AssertionError("HQ slot spacing below slotMargin=" + reqMargin + ": got " + minGap);
        }
        // Verify ZERO barbed_wire anywhere on perimeter wall, gates, or bastions (interior bunker slots excluded)
        Block barbedWire = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("superbwarfare:barbed_wire"));
        if (barbedWire != Blocks.AIR) {
            BlockPos.MutableBlockPos bp = new BlockPos.MutableBlockPos();
            int yLo = Math.max(49, hqs.baseY());
            int yHi = hqs.baseY() + 12;
            for (int x = hqs.minX(); x <= hqs.maxX(); x += 2) {
                for (int z = hqs.minZ(); z <= hqs.maxZ(); z += 2) {
                    boolean insideInteriorSlot = false;
                    for (StructureRegistry.StructureEntry s : hqSlots) {
                        if (x >= s.padMinX() - 1 && x <= s.padMaxX() + 1 && z >= s.padMinZ() - 1 && z <= s.padMaxZ() + 1) {
                            insideInteriorSlot = true;
                            break;
                        }
                    }
                    if (insideInteriorSlot) continue;
                    for (int y = yLo; y <= yHi; y++) {
                        if (ow.getBlockState(bp.set(x, y, z)).is(barbedWire)) {
                            throw new AssertionError("Found forbidden barbed_wire on perimeter wall/gate at " + bp);
                        }
                    }
                }
            }
        }
        if (innerT0 != 7 || outerT1 != 8 || gates != 4 || bastions < 4) {
            throw new AssertionError(String.format("Unexpected HQ counts for %s: innerT0=%d outerT1=%d gates=%d bastions=%d",
                    mode, innerT0, outerT1, gates, bastions));
        }
        verifyInWorldPerimeterFloodFill(ow, reg, hqs);
        return String.format("mode=%s,innerT0=%d,outerT1=%d,gates=%d,bastions=%d,minGap=%d,noBarbedWire=true,sealed=true,citDist=%.0f",
                mode.id(), innerT0, outerT1, gates, bastions, minGap, dist);
    }

    private static void verifyInWorldPerimeterFloodFill(
            ServerLevel ow, StructureRegistry reg, StructureRegistry.HqCompoundState hqs
    ) {
        int bMinX = hqs.minX() - 2;
        int bMinZ = hqs.minZ() - 2;
        int bMaxX = hqs.maxX() + 2;
        int bMaxZ = hqs.maxZ() + 2;
        int w = bMaxX - bMinX + 1;
        int h = bMaxZ - bMinZ + 1;

        Block cutDeepslate = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("create:cut_deepslate_bricks"));
        Block skyStone = BuiltInRegistries.BLOCK.get(ResourceLocation.parse("ae2:sky_stone_brick"));
        List<StructureRegistry.StructureEntry> gates = reg.listByKind(StructureRegistry.StructureKind.HQ_GATE);
        List<StructureRegistry.StructureEntry> bastions = reg.listByKind(StructureRegistry.StructureKind.HQ_BASTION);
        int yLow = Math.max(49, hqs.baseY() - 6);
        int yHigh = hqs.baseY() + 14;

        boolean[] blocked = new boolean[w * h];
        BlockPos.MutableBlockPos mpos = new BlockPos.MutableBlockPos();
        for (int gz = 0; gz < h; gz++) {
            int wz = bMinZ + gz;
            for (int gx = 0; gx < w; gx++) {
                int wx = bMinX + gx;
                boolean isWall = false;
                for (StructureRegistry.StructureEntry g : gates) {
                    if (wx >= g.minX() && wx <= g.maxX() && wz >= g.minZ() && wz <= g.maxZ()) {
                        isWall = true;
                        break;
                    }
                }
                if (!isWall) {
                    for (StructureRegistry.StructureEntry b : bastions) {
                        if (wx >= b.minX() && wx <= b.maxX() && wz >= b.minZ() && wz <= b.maxZ()) {
                            int byLow = Math.max(49, b.minY() + 1);
                            int byHigh = Math.min(b.maxY(), b.minY() + 4);
                            for (int y = byLow; y <= byHigh; y++) {
                                if (!ow.getBlockState(mpos.set(wx, y, wz)).isAir()) {
                                    isWall = true;
                                    break;
                                }
                            }
                            if (isWall) break;
                        }
                    }
                }
                if (!isWall) {
                    for (int y = yLow; y <= yHigh; y++) {
                        Block blk = ow.getBlockState(mpos.set(wx, y, wz)).getBlock();
                        if (blk == cutDeepslate || blk == skyStone) {
                            isWall = true;
                            break;
                        }
                    }
                }
                blocked[gz * w + gx] = isWall;
            }
        }

        boolean[] visited = new boolean[w * h];
        int[] parent = new int[w * h];
        java.util.Arrays.fill(parent, -1);
        java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
        for (int gx = 0; gx < w; gx++) {
            if (!blocked[gx]) { visited[gx] = true; q.add(gx); }
            int bot = (h - 1) * w + gx;
            if (!blocked[bot] && !visited[bot]) { visited[bot] = true; q.add(bot); }
        }
        for (int gz = 1; gz < h - 1; gz++) {
            int left = gz * w;
            if (!blocked[left] && !visited[left]) { visited[left] = true; q.add(left); }
            int right = gz * w + (w - 1);
            if (!blocked[right] && !visited[right]) { visited[right] = true; q.add(right); }
        }
        int[] dx = {1, -1, 0, 0};
        int[] dz = {0, 0, 1, -1};
        while (!q.isEmpty()) {
            int idx = q.poll();
            int gx = idx % w;
            int gz = idx / w;
            for (int k = 0; k < 4; k++) {
                int ngx = gx + dx[k];
                int ngz = gz + dz[k];
                if (ngx < 0 || ngx >= w || ngz < 0 || ngz >= h) continue;
                int nIdx = ngz * w + ngx;
                if (!visited[nIdx] && !blocked[nIdx]) {
                    visited[nIdx] = true;
                    parent[nIdx] = idx;
                    q.add(nIdx);
                }
            }
        }
        for (StructureRegistry.StructureEntry s : reg.listByKind(StructureRegistry.StructureKind.HQ_SLOT)) {
            int cx = (s.padMinX() + s.padMaxX()) / 2 - bMinX;
            int cz = (s.padMinZ() + s.padMaxZ()) / 2 - bMinZ;
            if (cx >= 0 && cx < w && cz >= 0 && cz < h && visited[cz * w + cx]) {
                // Walk path from outside boundary to breached slot and record perimeter crossings near max radius
                List<String> pathInfo = new ArrayList<>();
                int cur = cz * w + cx;
                while (cur >= 0) {
                    int px = bMinX + (cur % w);
                    int pz = bMinZ + (cur / w);
                    int adjBlocked = 0;
                    for (int k = 0; k < 4; k++) {
                        int nx = cur % w + dx[k];
                        int nz = cur / w + dz[k];
                        if (nx >= 0 && nx < w && nz >= 0 && nz < h && blocked[nz * w + nx]) adjBlocked++;
                    }
                    if (adjBlocked >= 1 && pathInfo.size() < 12) {
                        Block bTop = ow.getBlockState(mpos.set(px, hqs.baseY() + 2, pz)).getBlock();
                        Block bMid = ow.getBlockState(mpos.set(px, hqs.baseY(), pz)).getBlock();
                        Block bLo = ow.getBlockState(mpos.set(px, Math.max(49, hqs.baseY() - 2), pz)).getBlock();
                        pathInfo.add("(" + px + "," + pz + ":"
                                + BuiltInRegistries.BLOCK.getKey(bLo).getPath() + "/"
                                + BuiltInRegistries.BLOCK.getKey(bMid).getPath() + "/"
                                + BuiltInRegistries.BLOCK.getKey(bTop).getPath() + ")");
                    }
                    cur = parent[cur];
                }
                throw new AssertionError("In-world ServerLevel flood-fill breached perimeter wall into slot " + s.slotId()
                        + " baseY=" + hqs.baseY() + " nearWall=" + pathInfo);
            }
        }
    }

    private static String verifyBedrockAndCrust(ServerLevel ow, CampaignSavedData data) {
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null) throw new AssertionError("Missing HqState");
        int checked = 0;
        for (int x = hqs.minX(); x <= hqs.maxX(); x += 12) {
            for (int z = hqs.minZ(); z <= hqs.maxZ(); z += 12) {
                ow.getChunk(x >> 4, z >> 4);
                if (!ow.getBlockState(new BlockPos(x, 48, z)).is(Blocks.BEDROCK)) {
                    throw new AssertionError("y=48 bedrock breached at (" + x + ", 48, " + z + ")");
                }
                checked++;
            }
        }
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (!e.materialized()) continue;
            int cx = (e.minX() + e.maxX()) / 2;
            int cz = (e.minZ() + e.maxZ()) / 2;
            ow.getChunk(cx >> 4, cz >> 4);
            if (!ow.getBlockState(new BlockPos(cx, 48, cz)).is(Blocks.BEDROCK)) {
                throw new AssertionError("y=48 bedrock breached under " + e.id() + " at (" + cx + ", 48, " + cz + ")");
            }
            checked++;
        }
        return "bedrock48IntactSamples=" + checked;
    }

    private static String verifyDualTrackReload(MinecraftServer srv) throws Exception {
        if (BlueprintManifest.get().templates().size() < 133 || BlueprintManifest.get().jsonBlueprints().size() < 2) {
            throw new AssertionError("Dual-track catalog incomplete: templates=" + BlueprintManifest.get().templates().size()
                    + " json=" + BlueprintManifest.get().jsonBlueprints().size());
        }
        srv.getCommands().performPrefixedCommand(srv.createCommandSourceStack(), "starfall reload");

        Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
        Path bCfgPath = cfgDir.resolve("buildings.json");
        Path pierPath = cfgDir.resolve("blueprints").resolve("json").resolve("sea_pier_dock.json");
        String orig = Files.readString(bCfgPath, StandardCharsets.UTF_8);
        String origPier = Files.readString(pierPath, StandardCharsets.UTF_8);
        double origMaxMs = StarfallConfig.get().buildings().maxMillisPerTick();
        try {
            Files.writeString(bCfgPath, "{ invalid buildings json", StandardCharsets.UTF_8);
            var bad = StarfallConfig.reload(cfgDir);
            if (bad.ok() || StarfallConfig.get().buildings().minWritableY() < 49) {
                throw new AssertionError("Malformed buildings.json did not preserve previous snapshot atomically");
            }

            // Test atomic StarfallConfig rollback via /starfall reload when JSON blueprint fails
            String modifiedCfg = orig.replaceFirst("\"maxMillisPerTick\"\\s*:\\s*[0-9.]+", "\"maxMillisPerTick\": 1.75");
            Files.writeString(bCfgPath, modifiedCfg, StandardCharsets.UTF_8);
            Files.writeString(pierPath, "{ corrupt sea pier json", StandardCharsets.UTF_8);
            srv.getCommands().performPrefixedCommand(srv.createCommandSourceStack(), "starfall reload");
            if (Math.abs(StarfallConfig.get().buildings().maxMillisPerTick() - origMaxMs) > 1e-6) {
                throw new AssertionError("StarfallConfig did NOT atomically roll back when blueprint reload failed! got="
                        + StarfallConfig.get().buildings().maxMillisPerTick() + " expected=" + origMaxMs);
            }
            if (!BlueprintManifest.get().jsonBlueprints().containsKey("json/sea_pier_dock")) {
                throw new AssertionError("BlueprintManifest lost cached json/sea_pier_dock on failed reload");
            }
        } finally {
            Files.writeString(bCfgPath, orig, StandardCharsets.UTF_8);
            Files.writeString(pierPath, origPier, StandardCharsets.UTF_8);
            StarfallConfig.reload(cfgDir);
            NbtBlueprintCache.reload(cfgDir);
        }
        return "templates=" + BlueprintManifest.get().templates().size() + ",json=" + BlueprintManifest.get().jsonBlueprints().size() + ",atomicGuard=ok";
    }

    private static String verifySlotUpgradeAndProtection(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        var r1 = BuildingEngineManager.upgradeSlot(srv, "command_hub", 1, StructureRegistry.ConstructionMode.INSTANT_SLICED);
        var r5 = BuildingEngineManager.upgradeSlot(srv, "command_hub", 5, StructureRegistry.ConstructionMode.INSTANT_SLICED);
        BuildingEngineManager.materialize(srv, "slot:command_hub");
        if (!r1.ok() || !r5.ok()) {
            throw new AssertionError("Slot upgrade T0->T1->T5 failed: " + r1.message() + " / " + r5.message());
        }

        StructureRegistry.StructureEntry hub = data.getStructureRegistry().findBySlot("command_hub");
        if (hub == null || hub.tier() != 5 || !hub.materialized()) {
            throw new AssertionError("command_hub did not reach T5 materialized");
        }
        SiteAnchor hq = data.getHqAnchor();
        if (!ow.getBlockState(new BlockPos(hq.x(), hq.y(), hq.z())).is(StarfallRegistry.BASTION_CORE.get())) {
            throw new AssertionError("bastion_core lost during T5 command_hub upgrade!");
        }
        // Check y=48 bedrock directly under command_hub (ground_y=14 underground shaft MUST be clamped >=49)
        for (int dx = -4; dx <= 4; dx += 4) {
            for (int dz = -4; dz <= 4; dz += 4) {
                if (!ow.getBlockState(new BlockPos(hq.x() + dx, 48, hq.z() + dz)).is(Blocks.BEDROCK)) {
                    throw new AssertionError("T5 command_hub shaft broke y=48 bedrock!");
                }
            }
        }

        // Verify StructureProtectionHandler negative + positive break branches
        FakePlayer surv = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeStructProt".getBytes(StandardCharsets.UTF_8)), "ProbeStructProt"));
        BlockPos createBlockPos = findBlockInNamespace(ow, hub, "create");
        if (createBlockPos == null) {
            createBlockPos = new BlockPos(hq.x() + 2, hq.y(), hq.z() + 2);
            ow.setBlock(createBlockPos, BuiltInRegistries.BLOCK.get(ResourceLocation.parse("create:industrial_iron_block")).defaultBlockState(), 3);
        }
        BlockPos nonCreatePos = new BlockPos(hq.x() + 1, hq.y(), hq.z() + 1);
        BlockState prevNonCreate = ow.getBlockState(nonCreatePos);
        try {
            surv.setGameMode(GameType.SURVIVAL);
            BlockEvent.BreakEvent brk = new BlockEvent.BreakEvent(ow, createBlockPos, ow.getBlockState(createBlockPos), surv);
            NeoForge.EVENT_BUS.post(brk);
            if (!brk.isCanceled()) {
                throw new AssertionError("StructureProtectionHandler did NOT cancel non-creative break of create: block inside HQ!");
            }

            // Positive branch (a): non-create vanilla block inside HQ is NOT cancelled
            ow.setBlock(nonCreatePos, Blocks.STONE_BRICKS.defaultBlockState(), 3);
            BlockEvent.BreakEvent vanillaBrk = new BlockEvent.BreakEvent(ow, nonCreatePos, Blocks.STONE_BRICKS.defaultBlockState(), surv);
            NeoForge.EVENT_BUS.post(vanillaBrk);
            if (vanillaBrk.isCanceled()) {
                throw new AssertionError("StructureProtectionHandler unexpectedly cancelled non-create block break inside HQ");
            }

            // Positive branch (b): creative player breaking create: block inside HQ is NOT cancelled
            surv.setGameMode(GameType.CREATIVE);
            BlockEvent.BreakEvent creativeBrk = new BlockEvent.BreakEvent(ow, createBlockPos, ow.getBlockState(createBlockPos), surv);
            NeoForge.EVENT_BUS.post(creativeBrk);
            if (creativeBrk.isCanceled()) {
                throw new AssertionError("StructureProtectionHandler unexpectedly cancelled creative player break");
            }
        } finally {
            surv.setGameMode(GameType.SURVIVAL);
            ow.setBlock(nonCreatePos, prevNonCreate, 3);
        }

        // Verify PROGRESSIVE_SITE mode + simulated cold-restart cache clear + completion
        String progSlot = "reactor_plant";
        if (data.getStructureRegistry().findBySlot(progSlot) == null) {
            throw new AssertionError("Missing slot for progressive test: " + progSlot);
        }
        var pRes = BuildingEngineManager.upgradeSlot(srv, progSlot, 1, StructureRegistry.ConstructionMode.PROGRESSIVE_SITE);
        if (!pRes.ok()) {
            throw new AssertionError("Progressive upgrade start failed: " + pRes.message());
        }
        var step1 = BuildingEngineManager.advanceSlotConstruction(srv, progSlot, 256);
        if (!step1.ok()) {
            throw new AssertionError("Progressive step1 failed: " + step1.message());
        }
        StructureRegistry.StructureEntry midEntry = data.getStructureRegistry().findBySlot(progSlot);
        if (midEntry == null || midEntry.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION || midEntry.placedBlocks() <= 0) {
            throw new AssertionError("Progressive slot did not enter UNDER_CONSTRUCTION with placedBlocks > 0");
        }
        BuildingEngineManager.clearProgressiveSlots(); // simulate cold restart clearing in-memory cache
        for (int iter = 0; iter < 50; iter++) {
            BuildingEngineManager.advanceSlotConstruction(srv, progSlot, 4096);
            var curProg = data.getStructureRegistry().findBySlot(progSlot);
            if (curProg != null && curProg.buildState() == StructureRegistry.BuildState.COMPLETED) {
                break;
            }
        }
        var doneProg = data.getStructureRegistry().findBySlot(progSlot);
        if (doneProg == null || doneProg.buildState() != StructureRegistry.BuildState.COMPLETED || doneProg.tier() != 1 || !doneProg.materialized()) {
            throw new AssertionError("Progressive slot failed to finish T1 after cold-restart cache clear");
        }
        return "commandHubTier=5,corePreserved=true,y48Intact=true,createProtection=ok,progressiveOk=" + progSlot;
    }

    private static String verifyMaterializeWorldAndRoads(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        var matOutpost = BuildingEngineManager.materialize(srv, "outpost_friendly_0");
        var matCitadel = BuildingEngineManager.materialize(srv, "enemy_citadel_shell");
        var matPoi = BuildingEngineManager.materialize(srv, "poi_0");
        var matAll = BuildingEngineManager.materialize(srv, "all");
        if (!matOutpost.ok() || !matCitadel.ok() || !matPoi.ok() || !matAll.ok()) {
            throw new AssertionError("Materialize failed");
        }
        StructureRegistry reg = data.getStructureRegistry();
        var wsCfg = StarfallConfig.get().buildings().worldStructures();
        int friendlyCount = reg.listByKind(StructureRegistry.StructureKind.OUTPOST_FRIENDLY).size();
        int enemyCount = reg.listByKind(StructureRegistry.StructureKind.OUTPOST_ENEMY).size();
        int poiCount = reg.listByKind(StructureRegistry.StructureKind.POI).size();
        int citadelCount = reg.listByKind(StructureRegistry.StructureKind.CITADEL_SHELL).size();
        if (friendlyCount != wsCfg.friendlyOutpostCount()
                || enemyCount != wsCfg.enemyOutpostCount()
                || poiCount != wsCfg.poiCount()
                || citadelCount != 1) {
            throw new AssertionError("World structure count mismatch: friendly=" + friendlyCount + "/" + wsCfg.friendlyOutpostCount()
                    + ", enemy=" + enemyCount + "/" + wsCfg.enemyOutpostCount()
                    + ", poi=" + poiCount + "/" + wsCfg.poiCount()
                    + ", citadel=" + citadelCount + "/1");
        }
        // Verify masked foundation (friendly_universal_t1 has hollow diagonal corners -> no square sky_stone_brick cap at bbox corner,
        // and water sites extend cardinal pier approaches out to depart endpoints with y>=49 pillars)
        StructureRegistry.StructureEntry f0 = reg.get("outpost_friendly_0");
        if (f0 != null) {
            BlueprintManifest.TemplateDef td0 = BlueprintManifest.get().templates().get(f0.blueprintId());
            int fy0 = Math.max(StarfallConfig.get().buildings().minWritableY(), f0.originY() + (td0 != null ? td0.groundY() : 0));
            List<ChunkSectionBatchWriter.BlockEdit> f0DryEdits = BuildingEngineManager.buildExternalWithFoundationEdits(
                    f0, StarfallConfig.get().buildings(),
                    (x, z) -> new TerrainGrid.ColumnSample(fy0, false, Math.max(49, fy0 - 8))
            );
            boolean cornerHasDeck = false;
            for (var ed : f0DryEdits) {
                if (ed.x() == f0.padMinX() && ed.z() == f0.padMinZ() && ed.y() == fy0 && !ed.state().isAir()) {
                    cornerHasDeck = true;
                    break;
                }
            }
            if (cornerHasDeck && td0 != null && "outposts/friendly_universal_t1".equals(td0.id())) {
                throw new AssertionError("Non-rectangular outpost_friendly_0 generated unwanted square corner deck at " + f0.padMinX() + "," + f0.padMinZ());
            }
            List<ChunkSectionBatchWriter.BlockEdit> f0WaterEdits = BuildingEngineManager.buildExternalWithFoundationEdits(
                    f0, StarfallConfig.get().buildings(),
                    (x, z) -> new TerrainGrid.ColumnSample(62, true, 52)
            );
            int cx0 = (f0.padMinX() + f0.padMaxX()) / 2;
            boolean hasWaterApproach = false;
            for (var ed : f0WaterEdits) {
                if (ed.y() < 49) {
                    throw new AssertionError("Outpost water foundation violated y>=49: " + ed.y());
                }
                if (ed.x() == cx0 && ed.z() == f0.padMaxZ() + 2 && ed.y() == fy0 && !ed.state().isAir()) {
                    hasWaterApproach = true;
                }
            }
            if (!hasWaterApproach) {
                throw new AssertionError("Water outpost cardinal bridge approach pier missing at z=" + (f0.padMaxZ() + 2));
            }
        }
        StructureRegistry.StructureEntry cit = reg.get("enemy_citadel_shell");
        if (cit == null || !cit.materialized()) {
            throw new AssertionError("enemy_citadel_shell not materialized");
        }
        int nonAir = 0;
        for (int y = cit.minY(); y <= Math.min(cit.maxY(), cit.minY() + 12); y += 2) {
            for (int x = cit.minX(); x <= cit.maxX(); x += 8) {
                for (int z = cit.minZ(); z <= cit.maxZ(); z += 8) {
                    if (!ow.getBlockState(new BlockPos(x, y, z)).isAir()) nonAir++;
                }
            }
        }
        if (nonAir < 10) {
            throw new AssertionError("enemy_citadel_shell has almost no blocks placed: " + nonAir);
        }
        int[] stats = verifyWorldRoadsAndPois(ow, data, true);
        int roadCount = stats[0];
        long totalPts = stats[1];
        long juncPts = stats[2];
        double juncRatio = totalPts == 0 ? 0.0 : (juncPts / (double) totalPts);
        // Verify bridge guardrails auto-connected via ChunkSectionBatchWriter
        int checkedBridgeFences = 0;
        int connectedBridgeFences = 0;
        for (StructureRegistry.StructureEntry r : reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT)) {
            for (int[] pt : r.roadCenterline()) {
                if (pt.length >= 4 && (pt[3] & RoadNetworkPlanner.BIT_BRIDGE) != 0 && (pt[3] & RoadNetworkPlanner.BIT_JUNCTION) == 0) {
                    int baseR = r.roadWidth() / 2;
                    for (int ox = -baseR; ox <= baseR; ox++) {
                        for (int oz = -baseR; oz <= baseR; oz++) {
                            var st = ow.getBlockState(new BlockPos(pt[0] + ox, pt[1] + 1, pt[2] + oz));
                            var key = BuiltInRegistries.BLOCK.getKey(st.getBlock());
                            if (key != null && "panelled_metal_fence".equals(key.getPath())) {
                                checkedBridgeFences++;
                                boolean anyConn = false;
                                for (var prop : st.getProperties()) {
                                    String pn = prop.getName();
                                    if ("north".equals(pn) || "south".equals(pn) || "east".equals(pn) || "west".equals(pn)) {
                                        var val = st.getValue(prop);
                                        if (Boolean.TRUE.equals(val) || (val != null && !"none".equalsIgnoreCase(val.toString()) && !"false".equalsIgnoreCase(val.toString()))) {
                                            anyConn = true;
                                            break;
                                        }
                                    }
                                }
                                if (anyConn) connectedBridgeFences++;
                            }
                        }
                    }
                    if (checkedBridgeFences >= 20) break;
                }
            }
            if (checkedBridgeFences >= 20) break;
        }
        if (checkedBridgeFences > 0 && connectedBridgeFences < Math.max(1, checkedBridgeFences / 2)) {
            throw new AssertionError("Bridge panelled_metal_fence blocks did not auto-connect ("
                    + connectedBridgeFences + "/" + checkedBridgeFences + " connected)");
        }
        // Verify floating/severed 2x2 spruce tree cleanup preserves y>=50 and leaves 0 floating wood/leaves
        int treeBaseX = data.getHqAnchor().x() + 18;
        int treeBaseZ = data.getHqAnchor().z() + 18;
        ow.getChunk(treeBaseX >> 4, treeBaseZ >> 4);
        int treeY = 120;
        var spruceLog = Blocks.SPRUCE_LOG.defaultBlockState();
        var spruceLeaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        for (int ty = treeY; ty <= treeY + 4; ty++) {
            for (int dx = 0; dx <= 1; dx++) {
                for (int dz = 0; dz <= 1; dz++) {
                    ow.setBlock(new BlockPos(treeBaseX + dx, ty, treeBaseZ + dz), spruceLog, 3);
                }
            }
        }
        ow.setBlock(new BlockPos(treeBaseX - 1, treeY + 3, treeBaseZ), spruceLeaf, 3);
        ow.setBlock(new BlockPos(treeBaseX + 2, treeY + 4, treeBaseZ + 1), spruceLeaf, 3);
        List<ChunkSectionBatchWriter.BlockEdit> cutEdits = List.of(
                new ChunkSectionBatchWriter.BlockEdit(treeBaseX, treeY, treeBaseZ, Blocks.AIR.defaultBlockState())
        );
        ChunkSectionBatchWriter.applyBatch(ow, cutEdits, 0, 100, Long.MAX_VALUE, StarfallConfig.get().buildings());
        boolean crownCleared = ow.getBlockState(new BlockPos(treeBaseX + 1, treeY + 4, treeBaseZ + 1)).isAir()
                && ow.getBlockState(new BlockPos(treeBaseX - 1, treeY + 3, treeBaseZ)).isAir();
        for (int ty = treeY; ty <= treeY + 4; ty++) {
            for (int dx = -1; dx <= 2; dx++) {
                for (int dz = -1; dz <= 2; dz++) {
                    BlockPos p = new BlockPos(treeBaseX + dx, ty, treeBaseZ + dz);
                    if (!ow.getBlockState(p).isAir()) ow.setBlock(p, Blocks.AIR.defaultBlockState(), 3);
                }
            }
        }
        if (!crownCleared) {
            throw new AssertionError("Severed 2x2 tree crown was not cleared cleanly by ChunkSectionBatchWriter");
        }
        return "allMaterialized=" + reg.all().size() + ",citadelSamples=" + nonAir + ",roads=" + roadCount
                + ",slopeGate=ok,juncRatio=" + String.format("%.2f", juncRatio)
                + ",fencesConnected=" + connectedBridgeFences + "/" + checkedBridgeFences + ",treeClear=ok";
    }

    private static int[] verifyWorldRoadsAndPois(ServerLevel ow, CampaignSavedData data, boolean checkLivePoiBlocks) {
        StructureRegistry reg = data.getStructureRegistry();
        int maxRise = StarfallConfig.get().buildings().roads().maxSlopeRisePer10Blocks();
        int bridgeValleyThresh = StarfallConfig.get().buildings().roads().bridgeValleyThreshold();
        TerrainGrid owGrid = BuildingEngineManager.createBackgroundTerrainGrid(ow);
        List<StructureRegistry.StructureEntry> roads = reg.listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT);
        long totalPts = 0;
        long juncPts = 0;
        for (StructureRegistry.StructureEntry r : roads) {
            if (!RoadNetworkPlanner.validateMaxSlope2Per10(r.roadCenterline(), maxRise)) {
                throw new AssertionError("World road " + r.id() + " violates max slope <= " + maxRise + " per 10 blocks");
            }
            for (int[] pt : r.roadCenterline()) {
                if (pt.length < 4) continue;
                totalPts++;
                int fl = pt[3];
                if ((fl & RoadNetworkPlanner.BIT_JUNCTION) != 0) juncPts++;
                if ((fl & RoadNetworkPlanner.BIT_BRIDGE) == 0) {
                    int surf = owGrid.sample(pt[0], pt[2]).surfaceY() - 1;
                    if (pt[1] - surf >= bridgeValleyThresh) {
                        throw new AssertionError("Non-bridge road point " + r.id() + " hovers " + (pt[1] - surf) + "m over terrain at (" + pt[0] + "," + pt[2] + ")");
                    }
                }
            }
        }
        double juncRatio = totalPts == 0 ? 0.0 : (juncPts / (double) totalPts);
        if (juncRatio >= 0.40) {
            throw new AssertionError("Excessive BIT_JUNCTION ratio (" + String.format("%.2f", juncRatio) + ") indicates self-crossing road bug");
        }
        int overpassMinDy = Math.max(StarfallConfig.get().buildings().roads().overpassMinDeltaY(),
                StarfallConfig.get().buildings().roads().roadClearanceHeight() + 3);
        Map<String, List<int[]>> routePoints = new LinkedHashMap<>();
        Map<String, Integer> routeWidths = new LinkedHashMap<>();
        for (StructureRegistry.StructureEntry r : roads) {
            String baseRoute = r.id().replaceFirst("_seg\\d+$", "");
            routeWidths.put(baseRoute, r.roadWidth());
            routePoints.computeIfAbsent(baseRoute, k -> new ArrayList<>()).addAll(r.roadCenterline());
        }
        List<String> rKeys = new ArrayList<>(routePoints.keySet());
        for (int a = 0; a < rKeys.size(); a++) {
            List<int[]> ptsA = routePoints.get(rKeys.get(a));
            int wA = routeWidths.get(rKeys.get(a));
            for (int b = a + 1; b < rKeys.size(); b++) {
                List<int[]> ptsB = routePoints.get(rKeys.get(b));
                double thresh = (wA + routeWidths.get(rKeys.get(b))) * 0.5 + 2.0;
                for (int[] pa : ptsA) {
                    double bestD = thresh;
                    int[] bestPb = null;
                    for (int[] pb : ptsB) {
                        double d = Math.hypot(pa[0] - pb[0], pa[2] - pb[2]);
                        if (d <= bestD) {
                            bestD = d;
                            bestPb = pb;
                        }
                    }
                    if (bestPb != null) {
                        int dy = Math.abs(pa[1] - bestPb[1]);
                        if (dy >= 3 && dy < overpassMinDy) {
                            throw new AssertionError("Forbidden mid-height road overlap dy=" + dy
                                    + " between " + rKeys.get(a) + " and " + rKeys.get(b)
                                    + " near (" + pa[0] + "," + pa[1] + "," + pa[2] + ")");
                        }
                    }
                }
            }
        }
        if (checkLivePoiBlocks) {
            for (StructureRegistry.StructureEntry poi : reg.listByKind(StructureRegistry.StructureKind.POI)) {
                if (!poi.materialized()) continue;
                BlueprintManifest.TemplateDef td = BlueprintManifest.get().templates().get(poi.blueprintId());
                if (td == null || td.groundY() <= 0) continue;
                int floorY = Math.max(StarfallConfig.get().buildings().minWritableY(), poi.originY() + td.groundY());
                int subBaseY = Math.max(StarfallConfig.get().buildings().minWritableY(), poi.originY());
                // Check basement interior excavation (not filled with solid stone/water)
                int airInside = 0;
                int cx = (poi.padMinX() + poi.padMaxX()) / 2;
                int cz = (poi.padMinZ() + poi.padMaxZ()) / 2;
                for (int dx = -4; dx <= 4; dx += 2) {
                    for (int dz = -4; dz <= 4; dz += 2) {
                        for (int y = subBaseY + 1; y < floorY; y++) {
                            if (ow.getBlockState(new BlockPos(cx + dx, y, cz + dz)).isAir()) {
                                airInside++;
                            }
                        }
                    }
                }
                if (airInside <= 0) {
                    throw new AssertionError("Basement POI " + poi.blueprintId() + " had 0 excavated interior AIR blocks below floorY=" + floorY);
                }
                // Check flush threshold apron continuity across bounding box edge to road socket
                BlueprintManifest.SocketDef rSock = WorldLayoutPlanner.findRoadSocket(td);
                if (rSock != null) {
                    int rotDeg = Math.round(poi.rotation());
                    boolean swapped = Math.floorMod(rotDeg, 180) == 90;
                    int rotSx = swapped ? td.sizeZ() : td.sizeX();
                    int rotSz = swapped ? td.sizeX() : td.sizeZ();
                    int[] rXZ = WorldLayoutPlanner.rotateLocalXZ(rSock.posX(), rSock.posZ(), td.sizeX(), td.sizeZ(), rotDeg);
                    int[] dir = WorldLayoutPlanner.rotatedFaceVec(rSock.face(), rotDeg);
                    int sockWX = poi.originX() + rXZ[0];
                    int sockWZ = poi.originZ() + rXZ[1];
                    int ax = dir[0] > 0 ? poi.originX() + rotSx : (dir[0] < 0 ? poi.originX() - 1 : sockWX);
                    int az = dir[1] > 0 ? poi.originZ() + rotSz : (dir[1] < 0 ? poi.originZ() - 1 : sockWZ);
                    BlockPos edgePos = new BlockPos(ax - dir[0], floorY, az - dir[1]);
                    if (ow.getBlockState(edgePos).isAir() || ow.getBlockState(edgePos).is(Blocks.WATER)) {
                        throw new AssertionError("POI " + poi.blueprintId() + " missing flush road-socket apron block at " + edgePos);
                    }
                }
            }
        }
        return new int[]{roads.size(), (int) Math.min(Integer.MAX_VALUE, totalPts), (int) Math.min(Integer.MAX_VALUE, juncPts)};
    }

    private static String setupDawnAndTriggerRollback(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, PendingRun run) {
        var startRes = CoreCampaignManager.startCampaign(srv);
        if (!startRes.ok() || data.getPhase() != CampaignPhase.ACTIVE || data.getDayNumber() != 1) {
            throw new AssertionError("startCampaign failed: " + startRes.message());
        }
        Path day1Bin = DawnStructureRestoreService.getDawnDir(srv).resolve("day_1.bin");
        if (!Files.exists(day1Bin)) {
            throw new AssertionError("DawnStructureRestoreService did not write day_1.bin");
        }

        // 1. Damage a perimeter wall block on a bastion via real BreakEvent
        StructureRegistry.StructureEntry bastion = data.getStructureRegistry().listByKind(StructureRegistry.StructureKind.HQ_BASTION).get(0);
        BlockPos wallPos = findSolidNonProtectedBlock(ow, bastion);
        if (wallPos == null) throw new AssertionError("Could not find solid unprotected block in bastion");
        run.damagedWallPos = wallPos;
        run.expectedWallState = ow.getBlockState(wallPos);
        FakePlayer builder = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbePostDawn".getBytes(StandardCharsets.UTF_8)), "ProbePostDawn"));
        builder.setGameMode(GameType.SURVIVAL);
        BlockEvent.BreakEvent wallBrk = new BlockEvent.BreakEvent(ow, wallPos, run.expectedWallState, builder);
        NeoForge.EVENT_BUS.post(wallBrk);
        if (wallBrk.isCanceled()) {
            throw new AssertionError("Unexpected protection cancel on non-create bastion masonry at " + wallPos);
        }
        ow.setBlock(wallPos, Blocks.AIR.defaultBlockState(), 3);

        // 2. Place a post-dawn block inside slot:arms_logistics (capture BlockSnapshot BEFORE setBlock!)
        StructureRegistry.StructureEntry arms = data.getStructureRegistry().findBySlot("arms_logistics");
        if (arms == null) throw new AssertionError("arms_logistics missing");
        run.armsPreOx = arms.originX();
        run.armsPreOy = arms.originY();
        run.armsPreOz = arms.originZ();
        run.armsPreMinX = arms.minX();
        run.armsPreMinY = arms.minY();
        run.armsPreMinZ = arms.minZ();
        run.armsPreMaxX = arms.maxX();
        run.armsPreMaxY = arms.maxY();
        run.armsPreMaxZ = arms.maxZ();
        BlockPos addedPos = new BlockPos(arms.padMinX() + 1, arms.minY() + 3, arms.padMinZ() + 1);
        run.postDawnAddedPos = addedPos;
        BlockSnapshot prePlaceSnap = BlockSnapshot.create(ow.dimension(), ow, addedPos);
        ow.setBlock(addedPos, Blocks.COBBLESTONE.defaultBlockState(), 3);
        NeoForge.EVENT_BUS.post(new BlockEvent.EntityPlaceEvent(
                prePlaceSnap,
                Blocks.AIR.defaultBlockState(),
                builder
        ));

        // 3. Upgrade arms_logistics post-dawn to T2 & upgrade first road segment to T3
        BuildingEngineManager.upgradeSlot(srv, "arms_logistics", 2, StructureRegistry.ConstructionMode.INSTANT_SLICED);
        BuildingEngineManager.materialize(srv, "slot:arms_logistics");
        List<StructureRegistry.StructureEntry> roads = data.getStructureRegistry().listByKind(StructureRegistry.StructureKind.ROAD_SEGMENT);
        if (!roads.isEmpty()) {
            run.upgradedRoadId = roads.get(0).id();
            var roadUp = BuildingEngineManager.upgradeTarget(srv, run.upgradedRoadId, 3, StructureRegistry.ConstructionMode.INSTANT_SLICED);
            if (!roadUp.ok()) {
                throw new AssertionError("Post-dawn road upgrade failed: " + roadUp.message());
            }
            BuildingEngineManager.materialize(srv, run.upgradedRoadId);
            if (data.getStructureRegistry().get(run.upgradedRoadId).tier() != 3) {
                throw new AssertionError("Road did not reach tier 3 before core_zero");
            }
        }

        // 4. Trigger core_zero rollback
        var dmg = CoreCampaignManager.damageCore(srv, 5000);
        if (!dmg.ok()) {
            throw new AssertionError("damageCore failed: " + dmg.message());
        }
        return "day1Bin=ok,mutated=wall+postDawn+tier2,coreZeroTriggered=true";
    }

    private static String verifyDawnRestored(ServerLevel ow, CampaignSavedData data, PendingRun run) {
        if (data.getPendingDawnRestoreDay() != 0) {
            throw new AssertionError("pendingDawnRestoreDay not cleared");
        }
        BlockState wallAfter = ow.getBlockState(run.damagedWallPos);
        if (wallAfter.isAir()) {
            throw new AssertionError("DawnRestoreHook failed to restore damaged bastion block at " + run.damagedWallPos);
        }
        if (!ow.getBlockState(run.postDawnAddedPos).isAir()) {
            throw new AssertionError("DawnRestoreHook failed to remove post-dawn added block at " + run.postDawnAddedPos);
        }
        StructureRegistry.StructureEntry arms = data.getStructureRegistry().findBySlot("arms_logistics");
        StructureRegistry.StructureEntry hub = data.getStructureRegistry().findBySlot("command_hub");
        if (arms == null || arms.tier() != 0) {
            throw new AssertionError("Post-dawn slot upgrade arms_logistics did NOT roll back to T0 (tier=" + (arms == null ? -1 : arms.tier()) + ")");
        }
        if (arms.originX() != run.armsPreOx || arms.originY() != run.armsPreOy || arms.originZ() != run.armsPreOz
                || arms.minX() != run.armsPreMinX || arms.minZ() != run.armsPreMinZ
                || arms.maxX() != run.armsPreMaxX || arms.maxZ() != run.armsPreMaxZ) {
            throw new AssertionError("arms_logistics origin/bounds mismatch after DawnRestoreHook rollback!");
        }
        BlueprintManifest.TemplateDef armsDef = BlueprintManifest.get().templates().get(arms.blueprintId());
        int armsFloorY = arms.originY() + (armsDef != null ? armsDef.groundY() : 0);
        int armsCenterX = (arms.padMinX() + arms.padMaxX()) / 2;
        int armsCenterZ = (arms.padMinZ() + arms.padMaxZ()) / 2;
        if (ow.getBlockState(new BlockPos(armsCenterX, armsFloorY - 1, armsCenterZ)).isAir()
                || ow.getBlockState(new BlockPos(armsCenterX, armsFloorY - 2, armsCenterZ)).isAir()) {
            throw new AssertionError("Subfloor hollow cavern detected under rolled-back arms_logistics pad at floorY=" + armsFloorY);
        }
        if (hub == null || hub.tier() != 5) {
            throw new AssertionError("Pre-dawn command_hub T5 was unexpectedly lost during rollback!");
        }
        SiteAnchor hq = data.getHqAnchor();
        if (!ow.getBlockState(new BlockPos(hq.x(), hq.y(), hq.z())).is(StarfallRegistry.BASTION_CORE.get())) {
            throw new AssertionError("bastion_core missing after DawnRestoreHook");
        }
        if (run.upgradedRoadId != null) {
            StructureRegistry.StructureEntry roadAfter = data.getStructureRegistry().get(run.upgradedRoadId);
            if (roadAfter == null || roadAfter.tier() != 1) {
                throw new AssertionError("Post-dawn road upgrade did not roll back to T1 on core_zero: "
                        + (roadAfter != null ? roadAfter.tier() : -1));
            }
        }
        return "wallRestored=true,postDawnRemoved=true,armsRolledBackT0=true,roadRolledBackT1=true,armsBoundsAndSubfloor=ok,hubKeptT5=true";
    }

    private static String verifyModeSpecific(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, TerrainMode mode) {
        StructureRegistry reg = data.getStructureRegistry();
        if (mode == TerrainMode.SEA) {
            SiteAnchor hq = data.getHqAnchor();
            if (hq.y() < StarfallConfig.get().buildings().seaDeckY()) {
                throw new AssertionError("SEA HQ y below seaDeckY: " + hq.y());
            }
            // Start Day 1 BEFORE materializing external outpost_friendly_1 so post-dawn streaming + core_zero cleanup is tested in SEA mode
            String streamId = "outpost_friendly_1";
            String inFlightId = "poi_1";
            StructureRegistry.StructureEntry preOutpost = reg.get(streamId);
            StructureRegistry.StructureEntry prePoi = reg.get(inFlightId);
            if (preOutpost == null || preOutpost.materialized() || prePoi == null || prePoi.materialized()) {
                throw new AssertionError("Expected outpost_friendly_1 and poi_1 to start PLANNED before Day 1 in SEA mode");
            }
            BlockPos streamedSolid = null;
            for (ChunkSectionBatchWriter.BlockEdit ed : NbtBlueprintCache.expandTemplateToEdits(
                    preOutpost.blueprintId(), preOutpost.originX(), preOutpost.originY(), preOutpost.originZ(),
                    preOutpost.rotation(), StarfallConfig.get().buildings())) {
                if (ed.y() >= StarfallConfig.get().buildings().minCutY() && !ed.state().isAir()) {
                    BlockPos candPos = new BlockPos(ed.x(), ed.y(), ed.z());
                    if (ow.getBlockState(candPos).isAir()) {
                        streamedSolid = candPos;
                        break;
                    }
                }
            }
            BlockPos inFlightSolid = null;
            for (ChunkSectionBatchWriter.BlockEdit ed : NbtBlueprintCache.expandTemplateToEdits(
                    prePoi.blueprintId(), prePoi.originX(), prePoi.originY(), prePoi.originZ(),
                    prePoi.rotation(), StarfallConfig.get().buildings())) {
                if (ed.y() >= StarfallConfig.get().buildings().minCutY() && !ed.state().isAir()) {
                    BlockPos candPos = new BlockPos(ed.x(), ed.y(), ed.z());
                    if (ow.getBlockState(candPos).isAir()) {
                        inFlightSolid = candPos;
                        break;
                    }
                }
            }
            if (streamedSolid == null || inFlightSolid == null) {
                throw new AssertionError("Could not find air target voxel inside PLANNED streamed/in-flight test structures");
            }
            var startSea = CoreCampaignManager.startCampaign(srv);
            if (!startSea.ok()) {
                throw new AssertionError("SEA startCampaign failed: " + startSea.message());
            }

            // Materialize sea harbors & outpost_friendly_1, while keeping poi_1 in-flight UNDER_CONSTRUCTION (not materialized)
            for (StructureRegistry.StructureEntry h : reg.listByKind(StructureRegistry.StructureKind.SEA_HARBOR)) {
                BuildingEngineManager.materialize(srv, h.id());
            }
            BuildingEngineManager.materialize(srv, streamId);

            int harbors = reg.listByKind(StructureRegistry.StructureKind.SEA_HARBOR).size();
            if (harbors < 3) {
                throw new AssertionError("Expected 3 sea harbor docks, got " + harbors);
            }
            boolean hasJsonPier = reg.all().stream().anyMatch(e -> "json/sea_pier_dock".equals(e.blueprintId()) && e.materialized());
            if (!hasJsonPier) {
                throw new AssertionError("SEA mode did not materialize json/sea_pier_dock");
            }

            // Confirm post-dawn streamed outpost_friendly_1 placed blocks, start in-flight poi_1 partially, and upgrade arms_logistics T0->T2
            StructureRegistry.StructureEntry streamed = reg.get(streamId);
            if (streamed == null || !streamed.materialized()) {
                throw new AssertionError("Post-dawn materialize failed for " + streamId);
            }
            if (ow.getBlockState(streamedSolid).isAir()) {
                throw new AssertionError("Post-dawn streamed outpost did not place target block at " + streamedSolid);
            }
            ow.getChunk(inFlightSolid.getX() >> 4, inFlightSolid.getZ() >> 4);
            BuildingEngineManager.enqueueSingleEntry(srv, ow, data, prePoi, SlicedBuildScheduler.JobCategory.STREAM_BUILD, StarfallConfig.get().buildings());
            BuildingEngineManager.getScheduler().tick(ow, data, StarfallConfig.get().buildings());
            StructureRegistry.StructureEntry midPoi = reg.get(inFlightId);
            if (midPoi == null || midPoi.buildState() != StructureRegistry.BuildState.UNDER_CONSTRUCTION || midPoi.materialized()) {
                throw new AssertionError("Expected poi_1 to be in-flight UNDER_CONSTRUCTION & !materialized before core_zero");
            }

            BuildingEngineManager.upgradeSlot(srv, "arms_logistics", 2, StructureRegistry.ConstructionMode.INSTANT_SLICED);
            BuildingEngineManager.materialize(srv, "slot:arms_logistics");

            var seaDmg = CoreCampaignManager.damageCore(srv, 5000);
            if (!seaDmg.ok()) {
                throw new AssertionError("SEA damageCore failed: " + seaDmg.message());
            }
            BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());

            StructureRegistry.StructureEntry rolledOutpost = reg.get(streamId);
            if (rolledOutpost == null || rolledOutpost.materialized()) {
                throw new AssertionError("Post-dawn streamed outpost_friendly_1 was NOT reverted to PLANNED on core_zero");
            }
            if (!ow.getBlockState(streamedSolid).isAir() && !ow.getBlockState(streamedSolid).is(Blocks.WATER)) {
                throw new AssertionError("Post-dawn streamed outpost blocks were NOT cleared on core_zero at " + streamedSolid);
            }
            StructureRegistry.StructureEntry rolledPoi = reg.get(inFlightId);
            if (rolledPoi == null || rolledPoi.materialized()
                    || rolledPoi.buildState() != StructureRegistry.BuildState.PLANNED
                    || BuildingEngineManager.getScheduler().isQueuedOrActive(inFlightId)) {
                throw new AssertionError("In-flight post-dawn STREAM_BUILD poi_1 was NOT cancelled/reverted on core_zero");
            }
            if (!ow.getBlockState(inFlightSolid).isAir() && !ow.getBlockState(inFlightSolid).is(Blocks.WATER)) {
                throw new AssertionError("Partial blocks of in-flight post-dawn poi_1 were NOT cleared on core_zero at " + inFlightSolid);
            }
            BuildingEngineManager.materialize(srv, "all"); // materialize remaining world structures/bridges cleanly for bedrock audit
            verifyWorldRoadsAndPois(ow, data, true);
            StructureRegistry.StructureEntry seaArms = reg.findBySlot("arms_logistics");
            if (seaArms == null || seaArms.tier() != 0) {
                throw new AssertionError("SEA arms_logistics did not roll back to T0");
            }
            BlueprintManifest.TemplateDef seaArmsDef = BlueprintManifest.get().templates().get(seaArms.blueprintId());
            int seaFloorY = seaArms.originY() + (seaArmsDef != null ? seaArmsDef.groundY() : 0);
            int seaCx = (seaArms.padMinX() + seaArms.padMaxX()) / 2;
            int seaCz = (seaArms.padMinZ() + seaArms.padMaxZ()) / 2;
            if (ow.getBlockState(new BlockPos(seaCx, seaFloorY - 1, seaCz)).isAir()) {
                throw new AssertionError("SEA DawnRestore left hollow subfloor under deck at y=" + (seaFloorY - 1));
            }
            if (!ow.getBlockState(new BlockPos(seaCx, 60, seaCz)).is(Blocks.WATER)) {
                throw new AssertionError("SEA DawnRestore did not restore underwater volume (y=60) to WATER");
            }
            return "seaDeckY=" + hq.y() + ",harbors=" + harbors + ",jsonPier=true,seaDawnStreamCleanup=ok";
        }
        BuildingEngineManager.materialize(srv, "all");
        verifyWorldRoadsAndPois(ow, data, true);
        // MOUNTAIN mode: verify terraced slot pads and retaining/terrace masonry along pad edges
        var slots = reg.listByKind(StructureRegistry.StructureKind.HQ_SLOT);
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        int terraceMasonry = 0;
        int baseY = hqs != null ? hqs.baseY() : 64;
        for (StructureRegistry.StructureEntry s : slots) {
            int[][] edges = {
                    {s.padMinX() - 1, s.padMinZ()},
                    {s.padMaxX() + 1, s.padMinZ()},
                    {s.padMinX(), s.padMinZ() - 1},
                    {s.padMinX(), s.padMaxZ() + 1}
            };
            for (int[] xz : edges) {
                for (int y = Math.max(49, s.minY() - 3); y <= Math.max(s.minY(), baseY); y++) {
                    if (!ow.getBlockState(new BlockPos(xz[0], y, xz[1])).isAir()) {
                        terraceMasonry++;
                    }
                }
            }
        }
        if (terraceMasonry < 4) {
            throw new AssertionError("MOUNTAIN mode lacks retaining/terrace masonry along slot pad borders: " + terraceMasonry);
        }
        return "mountainTerracedSlots=" + slots.size() + ",terraceMasonry=" + terraceMasonry;
    }

    private static String verifyPart2ColdRestart(MinecraftServer srv, ServerLevel ow) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null || !hqs.hqBuildComplete()) {
            throw new AssertionError("Post-restart hqBuildComplete lost!");
        }
        StructureRegistry.StructureEntry hub = reg.findBySlot("command_hub");
        StructureRegistry.StructureEntry arms = reg.findBySlot("arms_logistics");
        StructureRegistry.StructureEntry cit = reg.get("enemy_citadel_shell");
        if (hub == null || hub.tier() != 5 || arms == null || arms.tier() != 0 || cit == null || !cit.materialized()) {
            throw new AssertionError("Post-restart structure tiers/materialized state lost");
        }
        if (BuildingEngineManager.getScheduler().pendingJobCount() != 0) {
            throw new AssertionError("Cold restart queued duplicate build jobs: " + BuildingEngineManager.getScheduler().pendingJobCount());
        }
        if (data.getTrackedStructureDirtyCoords().isEmpty()) {
            throw new AssertionError("trackedStructureDirtyCoords empty after cold restart");
        }
        SiteAnchor hq = data.getHqAnchor();
        if (!ow.getBlockState(new BlockPos(hq.x(), hq.y(), hq.z())).is(StarfallRegistry.BASTION_CORE.get())) {
            throw new AssertionError("bastion_core missing after cold restart");
        }

        // Verify crash-safe pending_restore.bin recovery across simulated restart mid-DawnRestore
        int armsT0Ox = arms.originX();
        int armsT0Oy = arms.originY();
        int armsT0Oz = arms.originZ();
        var upRes = BuildingEngineManager.upgradeSlot(srv, "arms_logistics", 2, StructureRegistry.ConstructionMode.INSTANT_SLICED);
        BuildingEngineManager.materialize(srv, "slot:arms_logistics");
        if (!upRes.ok() || data.getStructureRegistry().findBySlot("arms_logistics").tier() != 2) {
            throw new AssertionError("Failed setup upgrade of arms_logistics for pending_restore resume check");
        }
        DawnStructureRestoreService.onDawnRestore(srv, data.getDawnSnapshots().latest());
        Path pendingBin = DawnDiffCodec.resolvePendingFile(DawnStructureRestoreService.getDawnDir(srv));
        if (!Files.exists(pendingBin) || data.getPendingDawnRestoreDay() <= 0) {
            throw new AssertionError("pending_restore.bin or pendingDawnRestoreDay missing during active restore");
        }
        BuildingEngineManager.getScheduler().clear(); // simulate abrupt server stop mid-rollback
        DawnStructureRestoreService.resumePendingRestore(srv, data);
        BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());
        if (data.getPendingDawnRestoreDay() != 0 || Files.exists(pendingBin)) {
            throw new AssertionError("pending_restore.bin or pendingDawnRestoreDay not cleared after resumed restore completion");
        }
        StructureRegistry.StructureEntry armsAfter = data.getStructureRegistry().findBySlot("arms_logistics");
        if (armsAfter == null || armsAfter.tier() != 0 || armsAfter.originX() != armsT0Ox || armsAfter.originY() != armsT0Oy || armsAfter.originZ() != armsT0Oz) {
            throw new AssertionError("Resumed DawnRestore did not restore arms_logistics T0 bounds");
        }
        BlueprintManifest.TemplateDef armsDef = BlueprintManifest.get().templates().get(armsAfter.blueprintId());
        int armsFloorY = armsAfter.originY() + (armsDef != null ? armsDef.groundY() : 0);
        int armsCx = (armsAfter.padMinX() + armsAfter.padMaxX()) / 2;
        int armsCz = (armsAfter.padMinZ() + armsAfter.padMaxZ()) / 2;
        if (ow.getBlockState(new BlockPos(armsCx, armsFloorY - 1, armsCz)).isAir()) {
            throw new AssertionError("Resumed DawnRestore left hollow subfloor under arms_logistics");
        }

        // Verify post-dawn damage persistence across simulated cold restart (HIGH #1 regression guard)
        StructureRegistry.StructureEntry bastion = reg.listByKind(StructureRegistry.StructureKind.HQ_BASTION).get(0);
        BlockPos bastPos = findSolidNonProtectedBlock(ow, bastion);
        if (bastPos == null) {
            throw new AssertionError("No unprotected solid block in bastion for cold-restart post-dawn dirty check");
        }
        FakePlayer tester = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeColdPostDawn".getBytes(StandardCharsets.UTF_8)), "ProbeColdPostDawn"));
        tester.setGameMode(GameType.SURVIVAL);
        NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(ow, bastPos, ow.getBlockState(bastPos), tester));
        ow.setBlock(bastPos, Blocks.AIR.defaultBlockState(), 3);
        if (data.getPostDawnDirtyOriginals().isEmpty()) {
            throw new AssertionError("CampaignSavedData.postDawnDirtyOriginals empty after ACTIVE BreakEvent");
        }
        DawnStructureRestoreService.seedFromSavedData(ow, data); // wipes RAM sets, reloads from CampaignSavedData
        DawnStructureRestoreService.onDawnRestore(srv, data.getDawnSnapshots().latest());
        BuildingEngineManager.getScheduler().drainAllImmediate(ow, data, StarfallConfig.get().buildings());
        if (ow.getBlockState(bastPos).isAir()) {
            throw new AssertionError("Post-dawn bastion damage NOT restored after simulated cold restart before core_zero");
        }
        return "persistedEntries=" + reg.all().size() + ",hubTier=5,armsTier=0,citadelMat=true,zeroDupJobs=true,pendingRestoreResume=ok,coldPostDawnDirty=ok";
    }

    private static BlockPos findSolidNonProtectedBlock(ServerLevel ow, StructureRegistry.StructureEntry entry) {
        for (int y = entry.minY() + 1; y <= entry.maxY(); y++) {
            for (int z = entry.minZ() + 2; z <= entry.maxZ() - 2; z += 2) {
                for (int x = entry.minX() + 2; x <= entry.maxX() - 2; x += 2) {
                    BlockPos p = new BlockPos(x, y, z);
                    BlockState st = ow.getBlockState(p);
                    if (st.isAir() || st.is(Blocks.BEDROCK)) continue;
                    String ns = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getNamespace();
                    if (!"create".equals(ns) && !"createbigcannons".equals(ns)) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    private static BlockPos findBlockInNamespace(ServerLevel ow, StructureRegistry.StructureEntry entry, String ns) {
        for (int y = entry.minY(); y <= entry.maxY(); y++) {
            for (int z = entry.minZ(); z <= entry.maxZ(); z += 2) {
                for (int x = entry.minX(); x <= entry.maxX(); x += 2) {
                    BlockPos p = new BlockPos(x, y, z);
                    ResourceLocation key = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(p).getBlock());
                    if (ns.equals(key.getNamespace())) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    private static BlockPos findSolidBlock(ServerLevel ow, StructureRegistry.StructureEntry entry) {
        for (int y = entry.minY() + 1; y <= entry.maxY(); y++) {
            for (int z = entry.minZ() + 2; z <= entry.maxZ() - 2; z += 2) {
                for (int x = entry.minX() + 2; x <= entry.maxX() - 2; x += 2) {
                    BlockPos p = new BlockPos(x, y, z);
                    BlockState st = ow.getBlockState(p);
                    if (!st.isAir() && !st.is(Blocks.BEDROCK)) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    @FunctionalInterface
    private interface CheckFn {
        String run() throws Exception;
    }

    private static boolean runCheck(List<Map<String, Object>> out, String name, CheckFn fn) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("name", name);
        try {
            String detail = fn.run();
            item.put("ok", true);
            item.put("detail", detail);
            out.add(item);
            return true;
        } catch (Throwable t) {
            item.put("ok", false);
            item.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
            out.add(item);
            return false;
        }
    }

    private static int finishReport(
            CommandSourceStack src,
            MinecraftServer srv,
            String stage,
            List<Map<String, Object>> checks,
            boolean allPass
    ) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("stage", stage);
        report.put("worldSeed", srv.overworld().getSeed());
        report.put("ok", allPass);
        report.put("checks", checks);

        try {
            Path outPath = srv.getServerDirectory().resolve("phase1_world_report_" + stage + ".json");
            Files.writeString(outPath, GSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (Exception ex) {
            src.sendFailure(Component.literal("Failed writing phase1 selftest report: " + ex.getMessage()));
            LOGGER.error("[SELFTEST_FAIL] stage={} writeError={}", stage, ex.getMessage());
            return 0;
        }

        if (allPass) {
            String msg = "[SELFTEST_PASS] phase1 stage=" + stage + " checks=" + checks.size();
            src.sendSuccess(() -> Component.literal(msg), false);
            LOGGER.info(msg);
            return 1;
        } else {
            String msg = "[SELFTEST_FAIL] phase1 stage=" + stage;
            src.sendFailure(Component.literal(msg));
            LOGGER.error(msg);
            return 0;
        }
    }
}
