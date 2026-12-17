package com.starfall.bastion;

import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureProtectionHandler;
import com.starfall.bastion.client.StarfallClientSetup;
import com.starfall.bastion.client.StarfallDownedClientState;
import com.starfall.bastion.command.StarfallCommands;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.core.LootFilterHandler;
import com.starfall.bastion.core.RecipeFilterService;
import com.starfall.bastion.core.SpawnSuppressionHandler;
import com.starfall.bastion.core.StarfallUpdateChecker;
import com.starfall.bastion.network.SyncDownedStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackSource;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.AddPackFindersEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

@Mod(StarfallRegistry.MOD_ID)
public final class StarfallBastionMod {
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallBastion");

    public StarfallBastionMod(IEventBus modBus) {
        Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
        StarfallConfig.ReloadResult initCfg = StarfallConfig.reload(cfgDir);
        if (!initCfg.ok()) {
            LOGGER.warn("[StarfallBastion] Config load warnings at boot: {}", initCfg.errors());
        }

        StarfallRegistry.register(modBus);

        modBus.addListener(this::onAddPackFinders);
        modBus.addListener(this::onRegisterPayloads);

        if (FMLEnvironment.dist == Dist.CLIENT) {
            StarfallClientSetup.initClient(modBus);
        }

        IEventBus gameBus = NeoForge.EVENT_BUS;
        gameBus.addListener(StarfallCommands::onRegisterCommands);
        gameBus.addListener(StarfallCommands::onServerTickPost);

        gameBus.addListener(CoreCampaignManager::onServerStarted);
        gameBus.addListener(CoreCampaignManager::onPlayerLoggedIn);
        gameBus.addListener(EventPriority.HIGH, CoreCampaignManager::onStagingDamageGuard);
        gameBus.addListener(CoreCampaignManager::onServerTickPost);

        DawnStructureRestoreService.registerHook();
        gameBus.addListener(EventPriority.LOW, BuildingEngineManager::onServerStarted);
        gameBus.addListener(BuildingEngineManager::onServerStopping);
        gameBus.addListener(BuildingEngineManager::onServerTickPost);
        gameBus.addListener(EventPriority.HIGH, StructureProtectionHandler::onBlockBreak);
        gameBus.addListener(EventPriority.LOW, DawnStructureRestoreService::onBlockPlace);
        gameBus.addListener(EventPriority.LOW, DawnStructureRestoreService::onBlockBreak);
        gameBus.addListener(EventPriority.LOW, DawnStructureRestoreService::onExplosionDetonate);

        gameBus.addListener(DownedAndRelicManager::onServerStarted);
        gameBus.addListener(DownedAndRelicManager::onPlayerLoggedIn);
        gameBus.addListener(DownedAndRelicManager::onPlayerLoggedOut);
        gameBus.addListener(EventPriority.HIGHEST, DownedAndRelicManager::onLivingDeath);
        gameBus.addListener(EventPriority.HIGH, DownedAndRelicManager::onDownedDamageGuard);
        gameBus.addListener(DownedAndRelicManager::onDownedAttackBlock);
        gameBus.addListener(DownedAndRelicManager::onDownedBlockBreak);
        gameBus.addListener(DownedAndRelicManager::onDownedBlockPlace);
        gameBus.addListener(DownedAndRelicManager::onDownedLeftClickBlock);
        gameBus.addListener(DownedAndRelicManager::onDownedRightClickItem);
        gameBus.addListener(EventPriority.HIGH, DownedAndRelicManager::onRightClickBlockHandler);
        gameBus.addListener(DownedAndRelicManager::onEntityInteract);
        gameBus.addListener(DownedAndRelicManager::onEntityInteractSpecific);
        gameBus.addListener(DownedAndRelicManager::onServerTickPost);

        gameBus.addListener(SpawnSuppressionHandler::onFinalizeSpawn);
        gameBus.addListener(RecipeFilterService::onServerStarted);
        gameBus.addListener(RecipeFilterService::onDatapackSync);
        gameBus.addListener(RecipeFilterService::onItemCrafted);
        gameBus.addListener(RecipeFilterService::onItemPickup);
        gameBus.addListener(RecipeFilterService::onBlockPlace);
        gameBus.addListener(RecipeFilterService::onRightClickBannedItem);
        gameBus.addListener(RecipeFilterService::onRightClickBlockBannedItem);
        gameBus.addListener(RecipeFilterService::onEntityInteractBannedItem);
        gameBus.addListener(RecipeFilterService::onEntityInteractSpecificBannedItem);
        gameBus.addListener(LootFilterHandler::onLivingDrops);

        gameBus.addListener((ServerStartedEvent ev) -> StarfallUpdateChecker.checkOnStartup(ev.getServer()));
    }

    private void onAddPackFinders(AddPackFindersEvent event) {
        if (event.getPackType() == PackType.SERVER_DATA) {
            event.addPackFinders(
                    ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "pack/starfall_worldgen_datapack"),
                    PackType.SERVER_DATA,
                    Component.literal("Starfall Bastion v2 Worldgen & Tags"),
                    PackSource.BUILT_IN,
                    true,
                    Pack.Position.TOP
            );
        } else if (event.getPackType() == PackType.CLIENT_RESOURCES) {
            event.addPackFinders(
                    ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "pack/starfall_zh_tw_resources"),
                    PackType.CLIENT_RESOURCES,
                    Component.literal("Starfall Bastion v2 L10n Resources"),
                    PackSource.BUILT_IN,
                    true,
                    Pack.Position.TOP
            );
        }
    }

    private void onRegisterPayloads(RegisterPayloadHandlersEvent event) {
        event.registrar("1").playToClient(
                SyncDownedStatePayload.TYPE,
                SyncDownedStatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallDownedClientState.applyPayload(payload))
        );
    }
}
