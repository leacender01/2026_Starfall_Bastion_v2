package com.starfall.bastion.core;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;

import java.util.Iterator;

/**
 * Pure-Java 3-resource hostile loot handler replacing LootJS:
 * - Clears vanilla junk drops per config/starfall/loot.json
 * - Awards Tactical Credits to killer wallet (scaled by difficulty) & Tech Cores for elites/bosses
 */
public final class LootFilterHandler {
    private LootFilterHandler() {}

    public static void onLivingDrops(LivingDropsEvent event) {
        LivingEntity le = event.getEntity();
        if (le == null || !CoreCampaignManager.isHostileEntity(le)) return;
        if (le.level().isClientSide()) return;

        StarfallConfig.Snapshot cfg = StarfallConfig.get();
        StarfallConfig.LootRules lootCfg = cfg.loot();

        if (lootCfg.clearVanillaJunkDrops()) {
            Iterator<ItemEntity> it = event.getDrops().iterator();
            while (it.hasNext()) {
                ItemEntity ie = it.next();
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(ie.getItem().getItem());
                if (key != null && RulePredicates.isJunkDrop(key.toString(), lootCfg)) {
                    it.remove();
                }
            }
        }

        Entity attacker = event.getSource() != null ? event.getSource().getEntity() : null;
        if (attacker instanceof ServerPlayer killer) {
            MinecraftServer server = killer.getServer();
            if (server == null) return;
            CampaignSavedData data = CampaignSavedData.get(server.overworld());
            StarfallConfig.DifficultyPreset preset = cfg.core().difficulties()
                    .getOrDefault(data.getDifficulty().id(), new StarfallConfig.DifficultyPreset("Standard", 1.0, 1.0, 1.0));
            boolean isBoss = le.getMaxHealth() >= 150.0f || le.getTags().contains("starfall_boss");
            boolean isElite = isBoss || le.getMaxHealth() >= 40.0f || le.getTags().contains("starfall_elite");
            long baseCredits = isElite ? lootCfg.eliteHostileCredits() : lootCfg.baseHostileCredits();
            long creditsAward = Math.max(0L, Math.round(baseCredits * preset.creditDropMult()));
            if (creditsAward > 0L) {
                data.getLedger().grantCredits(killer.getUUID(), creditsAward);
                data.setDirty();
            }
            if (isBoss && lootCfg.bossTechCoreDrop() > 0) {
                data.getLedger().grantTechCores(lootCfg.bossTechCoreDrop());
                data.setDirty();
                killer.sendSystemMessage(Component.literal("§d[戰利品] §f擊殺首領目標，團隊獲得 +" + lootCfg.bossTechCoreDrop() + " 科技核心！"));
            } else if (isElite && le.getRandom().nextDouble() < lootCfg.eliteTechCoreChance()) {
                data.getLedger().grantTechCores(1L);
                data.setDirty();
                killer.sendSystemMessage(Component.literal("§d[戰利品] §f擊殺菁英目標，團隊獲得 +1 科技核心！"));
            }
        }
    }
}
