package com.starfall.bastion.warfront;

import com.atsuishio.superbwarfare.entity.vehicle.base.VehicleEntity;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.FieldConstructionStore;
import com.starfall.bastion.defense.DefenseStore;
import com.starfall.bastion.defense.DefenseTargetingLogic;
import com.starfall.bastion.defense.MffsAllyFilter;
import com.starfall.bastion.defense.MffsShieldService;
import com.starfall.bastion.defense.PowerGridLogic;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.BossEvent;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Locale;

/**
 * Phase 6 Weather Disasters, Blood Moon Cross-Line Air/Sea Raids & Controlled Siege Blast Engine.
 * Hard redline: NEVER destroys AE2, CelesTech, MFFS, SecurityCraft, Create/CBC, Oritech, Bastion Core,
 * roads, or thin crust rock; ONLY damages allowed fortifications, HQ gates/perimeter, outpost shells,
 * and barracks outer masonry (automatically registering Phase 2 DamagedGhosts for Repair Hammer restoration).
 */
public final class WeatherAndBloodMoonService {
    private static ServerBossEvent BLOOD_MOON_BOSSBAR = null;
    private static int acidTickAccum = 0;

    private WeatherAndBloodMoonService() {}

    public static void resetRuntime() {
        acidTickAccum = 0;
        clearBossBar();
    }

    private static void clearBossBar() {
        if (BLOOD_MOON_BOSSBAR != null) {
            BLOOD_MOON_BOSSBAR.removeAllPlayers();
            BLOOD_MOON_BOSSBAR.setVisible(false);
            BLOOD_MOON_BOSSBAR = null;
        }
    }

    public static double getEffectiveDetectRangeMultiplier(ServerLevel ow, CampaignSavedData data, LivingEntity viewer) {
        if (data == null) return 1.0;
        WarfrontStore.WeatherState ws = data.getWarfrontStore().getWeather();
        if (!"dense_fog".equals(ws.activeWeather)) return 1.0;
        if (viewer instanceof ServerPlayer sp) {
            ItemStack head = sp.getItemBySlot(EquipmentSlot.HEAD);
            if (!head.isEmpty() && head.is(StarfallRegistry.NVG_GOGGLES.get())) {
                return 1.0;
            }
            for (int i = 0; i < 9; i++) {
                ItemStack hot = sp.getInventory().getItem(i);
                if (!hot.isEmpty() && hot.is(StarfallRegistry.NVG_GOGGLES.get())) {
                    return 1.0;
                }
            }
        }
        if (ow != null && viewer != null && !ow.canSeeSky(viewer.blockPosition().above())) {
            return 1.0;
        }
        return StarfallConfig.get().warfront().fogDetectRangeMult();
    }

    public static double getShieldRegenMultiplier(CampaignSavedData data) {
        if (data == null) return 1.0;
        if ("geomagnetic_interference".equals(data.getWarfrontStore().getWeather().activeWeather)) {
            return StarfallConfig.get().warfront().geomagneticShieldRegenMult();
        }
        return 1.0;
    }

    public static void tick(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int dtTicks) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.WeatherState w = ws.getWeather();
        long dayTime = ow.getDayTime();
        long tod = Math.floorMod(dayTime, 24000L);
        int dayNum = Math.max(1, data.getDayNumber());
        boolean isNight = tod >= 12500L && tod < 23500L;
        DifficultyId diff = data.getDifficulty();

        // 1. Trigger nightly weather roll at dusk (once per day)
        if (isNight && w.lastWeatherDay != dayNum) {
            w.lastWeatherDay = dayNum;
            String rolled = WarfrontDirectorLogic.pickNightWeather(diff, ow.getSeed() ^ (dayNum * 7919L), cfg);
            triggerWeather(srv, ow, data, rolled, 2400);
            if (WarfrontDirectorLogic.isBloodMoonDay(dayNum, diff, cfg) && !w.bloodMoonActive) {
                triggerBloodMoon(srv, ow, data, true);
            }
        }

        // 2. End Blood Moon & night weather cleanly at dawn
        if (!isNight) {
            if (w.bloodMoonActive) {
                stopBloodMoon(srv, ow, data);
            }
            if (!"calm".equals(w.activeWeather) && w.lastWeatherDay == dayNum) {
                w.activeWeather = "calm";
                w.weatherRemainingTicks = 0;
                ow.setWeatherParameters(12000, 0, false, false);
                broadcast(srv, "§a[黎明晴朗] §f夜間異常天候已隨黎明消散。");
                data.setDirty();
            }
        }
        if (w.weatherRemainingTicks > 0) {
            w.weatherRemainingTicks = Math.max(0, w.weatherRemainingTicks - dtTicks);
            if (w.weatherRemainingTicks == 0 && !"calm".equals(w.activeWeather)) {
                w.activeWeather = "calm";
                ow.setWeatherParameters(12000, 0, false, false);
                broadcast(srv, "§a[氣象恢復] §f異常天候已消散，戰場能見度與通訊恢復正常。");
                data.setDirty();
            }
        }

        // 3. Acid Storm outdoor damage pulse (indoor / roofed / enclosed vehicle immune; zero block grief)
        if ("acid_storm".equals(w.activeWeather)) {
            acidTickAccum += dtTicks;
            if (acidTickAccum >= cfg.acidRainIntervalTicks()) {
                acidTickAccum = 0;
                applyAcidRainPulse(srv, ow, cfg.acidRainDamagePerPulse());
            }
        } else {
            acidTickAccum = 0;
        }

        // 4. Blood Moon BossBar & Cross-Line Air/Sea Strike waves aimed at HQ
        if (w.bloodMoonActive) {
            ensureBossBar(srv, dayNum, tod);
            if (w.bloodMoonCrossLineSpawnedCount < 2 && data.getHqAnchor() != null) {
                long nowGt = ow.getGameTime();
                boolean elapsedOk = (nowGt - w.bloodMoonLastWaveGameTime) >= 2400L; // >= 2 min between waves
                if (w.bloodMoonCrossLineSpawnedCount == 0 || (tod >= 17500L && elapsedOk)) {
                    w.bloodMoonCrossLineSpawnedCount++;
                    w.bloodMoonLastWaveGameTime = nowGt;
                    spawnBloodMoonCrossLineRaid(srv, ow, data, w.bloodMoonCrossLineSpawnedCount);
                    data.setDirty();
                }
            }
        } else if (BLOOD_MOON_BOSSBAR != null) {
            clearBossBar();
        }
    }

    public static String triggerWeather(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, String rawKind, int durationTicks) {
        String kind = normalizeWeatherKind(rawKind);
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore.WeatherState w = data.getWarfrontStore().getWeather();
        w.activeWeather = kind;
        w.weatherRemainingTicks = "calm".equals(kind) ? 0 : Math.max(200, durationTicks);
        data.setDirty();

        switch (kind) {
            case "calm" -> {
                ow.setWeatherParameters(12000, 0, false, false);
                broadcast(srv, "§a[氣象控制] §f天空已恢復晴朗 (calm)。");
            }
            case "dense_fog" -> {
                ow.setWeatherParameters(0, w.weatherRemainingTicks, true, false);
                broadcast(srv, "§7§l[濃霧沙塵警報] §f能見度驟降（敵我索敵距 ×" + String.format(Locale.ROOT, "%.1f", cfg.fogDetectRangeMult()) + "，配戴夜視鏡或進室內免疫）。");
            }
            case "geomagnetic_interference" -> {
                ow.setWeatherParameters(0, w.weatherRemainingTicks, true, true);
                broadcast(srv, "§d§l[地磁干擾警報] §fMFFS 護盾回復效率降至 " + Math.round(cfg.geomagneticShieldRegenMult() * 100) + "% 並伴隨雷達雜訊！");
            }
            case "acid_storm" -> {
                ow.setWeatherParameters(0, w.weatherRemainingTicks, true, true);
                broadcast(srv, "§2§l[末日酸雨警報] §f腐蝕酸雨降臨！請進入屋頂建築或載具內避雨（零方塊腐蝕）。");
            }
            case "ion_storm" -> {
                ow.setWeatherParameters(0, w.weatherRemainingTicks, true, true);
                DefenseStore ds = data.getDefenseStore();
                int baseSec = cfg.ionStormBlackoutBaseSeconds();
                int durSec = ds.getPower().batteryStabilizeRemainingTicks > 0 ? Math.max(10, baseSec / 2) : baseSec;
                PowerGridLogic.triggerDisasterBlackout(ds, StarfallConfig.get().defense(), durSec, "disaster");
                ow.playSound(null, ow.getSharedSpawnPos(), SoundEvents.LIGHTNING_BOLT_THUNDER, SoundSource.WEATHER, 0.9f, 0.7f);
                broadcast(srv, "§5§l[離子電磁風暴警報] §f主電網遭脈衝跳電 " + durSec + " 秒！（倒數自動復電或至電廠 /starfall power reboot 緊急重啟）");
            }
        }
        return kind;
    }

    public static void triggerBloodMoon(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, boolean spawnImmediateRaid) {
        WarfrontStore.WeatherState w = data.getWarfrontStore().getWeather();
        w.bloodMoonActive = true;
        w.bloodMoonDay = Math.max(1, data.getDayNumber());
        w.bloodMoonCrossLineSpawnedCount = spawnImmediateRaid ? 1 : 0;
        w.bloodMoonLastWaveGameTime = spawnImmediateRaid ? ow.getGameTime() : -999999L;
        data.setDirty();
        ensureBossBar(srv, w.bloodMoonDay, Math.floorMod(ow.getDayTime(), 24000L));
        trySyncEnhancedCelestials(srv, true);
        SiteAnchor hq = data.getHqAnchor();
        if (hq != null) {
            ow.playSound(null, new BlockPos(hq.x(), hq.y(), hq.z()), SoundEvents.WITHER_SPAWN, SoundSource.HOSTILE, 0.85f, 0.75f);
        }
        broadcast(srv, "§4§l[血月警報｜Day " + w.bloodMoonDay + "] §c敵軍啟動越線空／海特襲與迫擊砲／破障工兵攻城！請堅守防空網與城門！");
        if (spawnImmediateRaid) {
            spawnBloodMoonCrossLineRaid(srv, ow, data, 1);
        }
    }

    public static void stopBloodMoon(MinecraftServer srv, ServerLevel ow, CampaignSavedData data) {
        WarfrontStore.WeatherState w = data.getWarfrontStore().getWeather();
        w.bloodMoonActive = false;
        w.bloodMoonCrossLineSpawnedCount = 0;
        clearBossBar();
        trySyncEnhancedCelestials(srv, false);
        WarfrontStore ws = data.getWarfrontStore();
        for (WarfrontStore.SquadUnitRecord u : ws.allUnitsSnapshot()) {
            if (u.isBloodMoonUnit) {
                WarfrontSquadAiService.discardUnitEntity(ow, ws, u);
                ws.removeUnit(u.id);
            }
        }
        data.setDirty();
        broadcast(srv, "§e[黎明破曉] §f血月危機解除，敵軍越線突襲部隊正在撤退。");
    }

    private static void ensureBossBar(MinecraftServer srv, int dayNum, long tod) {
        if (BLOOD_MOON_BOSSBAR == null) {
            BLOOD_MOON_BOSSBAR = new ServerBossEvent(
                    Component.literal("§4§l血月圍城 — Day " + dayNum),
                    BossEvent.BossBarColor.RED,
                    BossEvent.BossBarOverlay.PROGRESS
            );
            BLOOD_MOON_BOSSBAR.setVisible(true);
        }
        float prog = 1.0f - Math.max(0.0f, Math.min(1.0f, (tod - 12500L) / 11000.0f));
        BLOOD_MOON_BOSSBAR.setProgress(prog);
        BLOOD_MOON_BOSSBAR.setName(Component.literal("§4§l血月圍城 — Day " + dayNum + "（空／海越線特襲）"));
        for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
            if (!BLOOD_MOON_BOSSBAR.getPlayers().contains(sp)) {
                BLOOD_MOON_BOSSBAR.addPlayer(sp);
            }
        }
    }

    private static void trySyncEnhancedCelestials(MinecraftServer srv, boolean bloodMoon) {
        // Optional soft integration via command string (zero hard class import dependency!)
        try {
            if (bloodMoon) {
                srv.getCommands().performPrefixedCommand(
                        srv.createCommandSourceStack().withSuppressedOutput().withPermission(4),
                        "enhancedcelestials setLunarEvent enhancedcelestials:blood_moon"
                );
            } else {
                srv.getCommands().performPrefixedCommand(
                        srv.createCommandSourceStack().withSuppressedOutput().withPermission(4),
                        "enhancedcelestials setLunarEvent enhancedcelestials:default"
                );
            }
        } catch (Throwable ignored) {
        }
    }

    private static void spawnBloodMoonCrossLineRaid(MinecraftServer srv, ServerLevel ow, CampaignSavedData data, int waveIndex) {
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null) return;
        WarfrontDirectorLogic.ThreatResult threat = WarfrontDirectorLogic.computeThreatScore(
                data.getStructureRegistry(), data.getWarfrontStore(), data.getDayNumber(), StarfallConfig.get().warfront()
        );
        String heliType = (threat.threatTier() >= 4 || waveIndex >= 2) ? "superbwarfare:mi_28" : "superbwarfare:ah_6";
        double ang = ow.random.nextDouble() * Math.PI * 2.0;
        double hx = hq.x() + Math.cos(ang) * 72.0;
        double hz = hq.z() + Math.sin(ang) * 72.0;
        double hy = hq.y() + 18.0;
        WarfrontSquadAiService.spawnEnemyVehicle(ow, data, heliType, hx, hy, hz, true, false, true, "bloodmoon_air");

        // Sea flank assault on SEA terrain mode (or if open water exists near HQ)
        TerrainMode mode = data.getTerrainMode();
        if (mode == TerrainMode.SEA) {
            double sx = hq.x() - Math.cos(ang) * 68.0;
            double sz = hq.z() - Math.sin(ang) * 68.0;
            WarfrontSquadAiService.spawnEnemyVehicle(ow, data, "superbwarfare:speedboat", sx, 63.0, sz, false, true, true, "bloodmoon_sea");
        }
        // Paratrooper / breacher + mortar team outside HQ perimeter
        double px = hq.x() + Math.cos(ang) * 58.0;
        double pz = hq.z() + Math.sin(ang) * 58.0;
        double py = WarfrontSquadAiService.resolveGroundYFromSky(ow, (int) Math.floor(px), (int) Math.floor(pz), hq.y());
        WarfrontSquadAiService.spawnEnemySquad(ow, data, List.of("breacher", "mortar", "rifleman", "at"),
                px, py, pz, "hq", "bloodmoon_ground", true, false);
    }

    public static int applyAcidRainPulse(MinecraftServer srv, ServerLevel ow, float dmg) {
        int affected = 0;
        CampaignSavedData data = CampaignSavedData.get(ow);
        for (ServerPlayer sp : srv.getPlayerList().getPlayers()) {
            if (!sp.isAlive() || sp.level() != ow || sp.isCreative() || sp.isSpectator()) continue;
            if (isProtectedFromAcidRain(ow, sp)) continue;
            sp.hurt(ow.damageSources().magic(), dmg);
            affected++;
        }
        // Iterate tracked companion & warfront UUIDs instead of full ow.getAllEntities() scan
        for (var cr : data.getCompanionStore().allCompanions()) {
            if (!cr.alive) continue;
            Entity e = CompanionAiService.findEntity(ow, cr);
            if (e instanceof LivingEntity le && le.isAlive() && !isProtectedFromAcidRain(ow, le)) {
                le.hurt(ow.damageSources().magic(), dmg);
                affected++;
            }
        }
        for (var ur : data.getWarfrontStore().allUnits()) {
            if (!ur.alive || ur.isVehicle || ur.virtualized) continue;
            Entity e = WarfrontSquadAiService.findEntity(ow, ur.entityUuid);
            if (e instanceof LivingEntity le && le.isAlive() && !isProtectedFromAcidRain(ow, le)) {
                le.hurt(ow.damageSources().magic(), dmg);
                affected++;
            }
        }
        return affected;
    }

    public static boolean isProtectedFromAcidRain(ServerLevel ow, LivingEntity le) {
        if (le.isPassenger() && le.getVehicle() != null) return true;
        BlockPos head = le.blockPosition().above();
        if (!ow.canSeeSky(head)) return true;
        return false;
    }

    /**
     * Controlled mortar / breacher siege blast respecting ALL redlines:
     * 1. Zero friendly fire to enemy faction.
     * 2. Absorbs damage on active HQ MFFS dome/gate force fields first.
     * 3. Checks WarfrontDirectorLogic.evaluateProtectedBlockFilter for EVERY block in radius.
     * 4. Broken allowed blocks spawn ZERO item drops, register Phase 2 DamagedGhosts, and update structure integrity!
     */
    public static int applyControlledSiegeBlast(
            ServerLevel ow,
            CampaignSavedData data,
            Vec3 impact,
            double radius,
            float entityDamage,
            boolean allowShellBreak,
            String attackerLabel
    ) {
        if (ow == null || data == null || impact == null) return 0;
        double rad = Math.max(1.5, Math.min(7.0, radius));
        double radSq = rad * rad;

        // 1. Check MFFS shield absorption
        boolean shielded = false;
        BlockPos centerBp = BlockPos.containing(impact);
        for (int dy = -2; dy <= 2 && !shielded; dy++) {
            for (int dz = -2; dz <= 2 && !shielded; dz++) {
                for (int dx = -2; dx <= 2 && !shielded; dx++) {
                    BlockPos p = centerBp.offset(dx, dy, dz);
                    if (ow.isLoaded(p) && MffsShieldService.isForceFieldBlock(ow.getBlockState(p))) {
                        shielded = true;
                    }
                }
            }
        }
        if (shielded) {
            DefenseTargetingLogic.MffsAbsorbResult ab = DefenseTargetingLogic.absorbMffsDamage(
                    data.getDefenseStore().getMffs(), Math.max(1, Math.round(entityDamage * 6.0f))
            );
            if (ab.collapsedNow()) {
                broadcast(ow.getServer(), "§4§l[MFFS 崩潰] §c基地護盾在 " + attackerLabel + " 轟擊下過載崩潰！");
            }
            data.setDirty();
            ow.sendParticles(ParticleTypes.ELECTRIC_SPARK, impact.x, impact.y, impact.z, 18, 1.0, 0.8, 1.0, 0.12);
            ow.playSound(null, centerBp, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.HOSTILE, 0.9f, 1.15f);
            return 0;
        }

        // 2. Damage living entities & friendly vehicles (enemy faction immune to enemy siege blast)
        AABB box = new AABB(impact.x - rad, impact.y - rad, impact.z - rad, impact.x + rad, impact.y + rad, impact.z + rad);
        for (Entity e : ow.getEntities((Entity) null, box, Entity::isAlive)) {
            if (MffsAllyFilter.isExplicitEnemy(e)) continue;
            if (e.distanceToSqr(impact) > radSq) continue;
            if (e instanceof LivingEntity le) {
                le.hurt(ow.damageSources().explosion(null, null), entityDamage);
            } else if (e instanceof VehicleEntity ve && !ve.isWreck()) {
                ve.hurt(ow.damageSources().explosion(null, null), entityDamage);
            }
        }

        // 3. Controlled shell block damage with strict redline filter + Phase 2 DamagedGhost registration
        int brokenCount = 0;
        if (allowShellBreak) {
            int minCutY = StarfallConfig.get().buildings().minCutY();
            StructureRegistry reg = data.getStructureRegistry();
            FieldConstructionStore fieldStore = data.getFieldConstructionStore();
            int dayNum = Math.max(1, data.getDayNumber());
            int rCeil = (int) Math.ceil(rad);

            for (int dy = -rCeil; dy <= rCeil; dy++) {
                for (int dz = -rCeil; dz <= rCeil; dz++) {
                    for (int dx = -rCeil; dx <= rCeil; dx++) {
                        if (dx * dx + dy * dy + dz * dz > radSq) continue;
                        BlockPos bp = centerBp.offset(dx, dy, dz);
                        if (!ow.isLoaded(bp)) continue;
                        BlockState st = ow.getBlockState(bp);
                        if (st.isAir() || MffsShieldService.isForceFieldBlock(st)) continue;
                        ResourceLocation bk = BuiltInRegistries.BLOCK.getKey(st.getBlock());
                        String bid = bk == null ? "" : bk.toString();
                        String structId = WarfrontDirectorLogic.evaluateProtectedBlockFilter(
                                bid, reg, bp.getX(), bp.getY(), bp.getZ(), minCutY
                        );
                        if (structId == null) continue; // REDLINE PROTECTED!

                        String spec = NbtBlueprintCache.serializeBlockState(st);
                        fieldStore.recordDamagedGhost(bp.getX(), bp.getY(), bp.getZ(), structId, spec, dayNum);
                        DawnStructureRestoreService.recordDirtyPos(bp, st);
                        data.addTrackedStructureDirtyCoord(bp.asLong());
                        if (data.getPhase() == com.starfall.bastion.state.CampaignPhase.ACTIVE
                                || data.getPhase() == com.starfall.bastion.state.CampaignPhase.PAUSED) {
                            data.putPostDawnDirtyOriginal(bp.asLong(), spec);
                        }
                        ow.setBlock(bp, Blocks.AIR.defaultBlockState(), 2);
                        brokenCount++;

                        if (!structId.isEmpty()) {
                            onStructureShellBlockDamaged(ow.getServer(), data, structId);
                        }
                    }
                }
            }
            if (brokenCount > 0) {
                data.setDirty();
            }
        }

        ow.sendParticles(ParticleTypes.EXPLOSION_EMITTER, impact.x, impact.y, impact.z, 1, 0.2, 0.2, 0.2, 0.0);
        ow.sendParticles(ParticleTypes.LARGE_SMOKE, impact.x, impact.y + 0.4, impact.z, 14, 1.2, 0.7, 1.2, 0.04);
        ow.sendParticles(ParticleTypes.LAVA, impact.x, impact.y + 0.2, impact.z, 6, 0.6, 0.4, 0.6, 0.05);
        ow.playSound(null, centerBp, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.HOSTILE, 1.2f, 0.85f);
        return brokenCount;
    }

    public static void onStructureShellBlockDamaged(MinecraftServer srv, CampaignSavedData data, String structId) {
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        StructureRegistry.StructureEntry e = data.getStructureRegistry().get(structId);
        if (e == null) return;

        if (e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY || e.kind() == StructureRegistry.StructureKind.OUTPOST_ENEMY) {
            WarfrontStore.OutpostWarState st = ws.getOutpost(structId);
            if (st == null) {
                WarfrontStore.Faction owner = e.kind() == StructureRegistry.StructureKind.OUTPOST_FRIENDLY
                        ? WarfrontStore.Faction.FRIENDLY : WarfrontStore.Faction.ENEMY;
                st = new WarfrontStore.OutpostWarState(structId, owner, e.tier(), cfg.defaultOutpostShellIntegrityBlocks());
                ws.putOutpost(st);
            }
            st.damagedBlockCount++; // Uncapped so massive damage requires real proportional repair!
            WarfrontDirectorLogic.IntegrityResult ir = WarfrontDirectorLogic.evaluateStructureIntegrity(
                    st.damagedBlockCount, st.maxShellBlocks, st.disabled,
                    cfg.integrityDisableThreshold(), cfg.integrityRecoverThreshold()
            );
            st.integrityRatio = ir.ratio();
            st.disabled = ir.disabled();
            if (ir.changedDisabled() && ir.disabled()) {
                broadcast(srv, "§c§l[前哨失能警報] §f" + structId + " 結構完整度跌破 " + Math.round(ir.ratio() * 100) + "%！已暫停產礦與砲塔火力（請用維修槌修回 >=75% 恢復）。");
            }
        } else if (e.kind() == StructureRegistry.StructureKind.HQ_GATE
                || (e.kind() == StructureRegistry.StructureKind.HQ_SLOT && "barracks_quarters".equals(e.slotId()))) {
            String key = e.kind() == StructureRegistry.StructureKind.HQ_GATE ? e.id() : "barracks_quarters";
            int maxBlk = e.kind() == StructureRegistry.StructureKind.HQ_GATE
                    ? cfg.defaultHqGateIntegrityBlocks() : cfg.defaultBarracksIntegrityBlocks();
            WarfrontStore.StructureIntegrityRecord rec = ws.getOrCreateHqIntegrity(key, maxBlk);
            rec.damagedBlockCount++; // Uncapped so massive damage requires real proportional repair!
            WarfrontDirectorLogic.IntegrityResult ir = WarfrontDirectorLogic.evaluateStructureIntegrity(
                    rec.damagedBlockCount, rec.maxShellBlocks, rec.disabled,
                    cfg.integrityDisableThreshold(), cfg.integrityRecoverThreshold()
            );
            rec.integrityRatio = ir.ratio();
            rec.disabled = ir.disabled();
            if (ir.changedDisabled() && ir.disabled()) {
                String lbl = "barracks_quarters".equals(key) ? "兵營" : ("基地城門 " + key);
                broadcast(srv, "§c§l[基地設施受創失能] §f" + lbl + " 完整度跌破 " + Math.round(ir.ratio() * 100) + "%！功能暫緩（請用維修槌修復虛影至 >=75%）。");
            }
        }
    }

    public static void onStructureGhostRepaired(ServerLevel ow, CampaignSavedData data, String structId) {
        if (structId == null || structId.isBlank()) return;
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontStore.OutpostWarState op = ws.getOutpost(structId);
        if (op != null && op.damagedBlockCount > 0) {
            op.damagedBlockCount = Math.max(0, op.damagedBlockCount - 1);
            WarfrontDirectorLogic.IntegrityResult ir = WarfrontDirectorLogic.evaluateStructureIntegrity(
                    op.damagedBlockCount, op.maxShellBlocks, op.disabled,
                    cfg.integrityDisableThreshold(), cfg.integrityRecoverThreshold()
            );
            op.integrityRatio = ir.ratio();
            op.disabled = ir.disabled();
            if (ir.changedDisabled() && !ir.disabled()) {
                broadcast(ow.getServer(), "§a§l[前哨修復恢復] §f" + structId + " 完整度已達 " + Math.round(ir.ratio() * 100) + "%，產礦與防禦砲塔已重新上線！");
            }
            data.setDirty();
            return;
        }
        String key = "barracks_quarters".equals(structId) ? "barracks_quarters" : structId;
        StructureRegistry.StructureEntry se = data.getStructureRegistry().get(structId);
        if (se != null && se.kind() == StructureRegistry.StructureKind.HQ_SLOT && "barracks_quarters".equals(se.slotId())) {
            key = "barracks_quarters";
        }
        WarfrontStore.StructureIntegrityRecord rec = ws.getHqIntegrity(key);
        if (rec != null && rec.damagedBlockCount > 0) {
            rec.damagedBlockCount = Math.max(0, rec.damagedBlockCount - 1);
            WarfrontDirectorLogic.IntegrityResult ir = WarfrontDirectorLogic.evaluateStructureIntegrity(
                    rec.damagedBlockCount, rec.maxShellBlocks, rec.disabled,
                    cfg.integrityDisableThreshold(), cfg.integrityRecoverThreshold()
            );
            rec.integrityRatio = ir.ratio();
            rec.disabled = ir.disabled();
            if (ir.changedDisabled() && !ir.disabled()) {
                String lbl = "barracks_quarters".equals(key) ? "兵營" : ("基地城門 " + key);
                broadcast(ow.getServer(), "§a§l[基地設施恢復] §f" + lbl + " 完整度已達 " + Math.round(ir.ratio() * 100) + "%，已恢復完整功能！");
            }
            data.setDirty();
        }
    }

    public static String normalizeWeatherKind(String raw) {
        String s = raw == null ? "calm" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "clear", "calm" -> "calm";
            case "fog", "dense_fog" -> "dense_fog";
            case "ion", "emp", "ion_storm" -> "ion_storm";
            case "geo", "geomagnetic", "geomagnetic_interference" -> "geomagnetic_interference";
            case "acid", "acid_rain", "acid_storm" -> "acid_storm";
            default -> "calm";
        };
    }

    private static void broadcast(MinecraftServer srv, String msg) {
        if (srv != null) srv.getPlayerList().broadcastSystemMessage(Component.literal(msg), false);
    }
}
