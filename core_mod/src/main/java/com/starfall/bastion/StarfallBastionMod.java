package com.starfall.bastion;

import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.DawnStructureRestoreService;
import com.starfall.bastion.building.StructureProtectionHandler;
import com.starfall.bastion.client.StarfallClientSetup;
import com.starfall.bastion.client.StarfallConstructionClientState;
import com.starfall.bastion.client.StarfallDownedClientState;
import com.starfall.bastion.client.StarfallLogisticsClientState;
import com.starfall.bastion.command.StarfallCommands;
import com.starfall.bastion.companion.BaseMerchantService;
import com.starfall.bastion.companion.ClassLoadoutAndRefillService;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.companion.CompanionAndMerchantManager;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.CorridorEnforcementHandler;
import com.starfall.bastion.construction.HeavyCrateDeploymentService;
import com.starfall.bastion.construction.RepairHammerService;
import com.starfall.bastion.construction.SapperToolService;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.core.LootFilterHandler;
import com.starfall.bastion.core.RecipeFilterService;
import com.starfall.bastion.core.SpawnSuppressionHandler;
import com.starfall.bastion.core.StarfallUpdateChecker;
import com.starfall.bastion.defense.Ae2AndHelipadService;
import com.starfall.bastion.defense.CbcTurretService;
import com.starfall.bastion.defense.DefenseManager;
import com.starfall.bastion.defense.MffsShieldService;
import com.starfall.bastion.defense.SmartMinefieldService;
import com.starfall.bastion.defense.TaczTurretService;
import com.starfall.bastion.logistics.PhysicalCargoCarryService;
import com.starfall.bastion.logistics.PlayerFleetService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.network.C2SHammerModePayload;
import com.starfall.bastion.network.C2SShovelActionPayload;
import com.starfall.bastion.network.S2CCarryStatePayload;
import com.starfall.bastion.network.S2CDamagedGhostsPayload;
import com.starfall.bastion.network.S2CHammerStatePayload;
import com.starfall.bastion.network.S2CShovelStatePayload;
import com.starfall.bastion.network.S2CVehicleCargoPayload;
import com.starfall.bastion.network.SyncDownedStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.warfront.WarfrontManager;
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

        // Phase 2: 180m frontline corridor, Builder/Repair Hammer, Sapper tools, Heavy Sapper Crates
        gameBus.addListener(RepairHammerService::onServerStarted);
        gameBus.addListener(RepairHammerService::onServerTickPost);
        gameBus.addListener(EventPriority.HIGH, CorridorEnforcementHandler::onBlockPlace);
        gameBus.addListener(EventPriority.HIGH, CorridorEnforcementHandler::onBucketRightClickBlock);
        gameBus.addListener(EventPriority.HIGH, CorridorEnforcementHandler::onBucketRightClickItem);
        gameBus.addListener(EventPriority.HIGH, CorridorEnforcementHandler::onFluidPlaceBlock);
        gameBus.addListener(EventPriority.HIGH, CorridorEnforcementHandler::onBlockBreakHigh);
        gameBus.addListener(EventPriority.LOW, CorridorEnforcementHandler::onBlockBreakLow);
        gameBus.addListener(EventPriority.LOW, CorridorEnforcementHandler::onExplosionDetonateLow);
        gameBus.addListener(EventPriority.HIGH, CorridorEnforcementHandler::onBlockDrops);
        gameBus.addListener(EventPriority.HIGH, HeavyCrateDeploymentService::onRightClickCrateBlockPrePlace);
        gameBus.addListener(EventPriority.NORMAL, HeavyCrateDeploymentService::onCrateBlockPlaced);
        gameBus.addListener(EventPriority.HIGH, HeavyCrateDeploymentService::onEmplacementEntityInteract);
        gameBus.addListener(EventPriority.HIGH, HeavyCrateDeploymentService::onEmplacementEntityInteractSpecific);
        gameBus.addListener(HeavyCrateDeploymentService::onEntityDeath);
        gameBus.addListener(HeavyCrateDeploymentService::onEntityLeaveLevel);
        gameBus.addListener(HeavyCrateDeploymentService::onEntityJoinLevel);
        gameBus.addListener(EventPriority.HIGH, SapperToolService::onSapperLeftClickBreakCheck);
        gameBus.addListener(EventPriority.HIGH, SapperToolService::onRightClickBlock);
        gameBus.addListener(EventPriority.HIGH, SapperToolService::onRightClickItem);
        gameBus.addListener(EventPriority.HIGH, RepairHammerService::onRightClickBlock);
        gameBus.addListener(EventPriority.HIGH, RepairHammerService::onRightClickItem);
        gameBus.addListener(EventPriority.HIGH, RepairHammerService::onEntityInteract);
        gameBus.addListener(EventPriority.HIGH, RepairHammerService::onEntityInteractSpecific);
        gameBus.addListener(RepairHammerService::onPlayerDamaged);

        // Phase 3: Frontline Outpost Mining, HQ Refining, Physical Cargo Carry, Team Fleet, Pure-Java Supply Convoys
        gameBus.addListener(PhysicalCargoCarryService::onPlayerLoggedIn);
        gameBus.addListener(PhysicalCargoCarryService::onPlayerLoggedOut);
        gameBus.addListener(PhysicalCargoCarryService::onStartTracking);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onRightClickBlock);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onRightClickItemCarryGuard);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onUseItemCarryGuard);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onBlockPlaceCarryGuard);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onEntityInteract);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onEntityInteractSpecific);
        gameBus.addListener(EventPriority.HIGH, PhysicalCargoCarryService::onBlockBreak);
        gameBus.addListener(EventPriority.HIGH, PhysicalCargoCarryService::onItemPickupDawnGuard);
        gameBus.addListener(EventPriority.HIGH, PhysicalCargoCarryService::onBlockDrops);
        gameBus.addListener(EventPriority.LOW, PhysicalCargoCarryService::onBlockPlacedManual);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onAttackEntity);
        gameBus.addListener(EventPriority.HIGHEST, PhysicalCargoCarryService::onLeftClickBlock);
        gameBus.addListener(EventPriority.HIGH, PhysicalCargoCarryService::onCommand);
        gameBus.addListener(EventPriority.HIGH, PhysicalCargoCarryService::onEntityMount);
        gameBus.addListener(PhysicalCargoCarryService::onServerTickPost);

        gameBus.addListener(EventPriority.HIGH, PlayerFleetService::onEntityJoinLevel);
        gameBus.addListener(PlayerFleetService::onEntityLeaveLevel);
        gameBus.addListener(PlayerFleetService::onEntityMount);
        gameBus.addListener(EventPriority.LOW, PlayerFleetService::onCombatDamage);
        gameBus.addListener(EventPriority.LOW, PlayerFleetService::onAttackVehicleEntity);
        gameBus.addListener(PlayerFleetService::onServerTickPost);

        gameBus.addListener(EventPriority.LOWEST, SupplyConvoyManager::onServerStarted);
        gameBus.addListener(SupplyConvoyManager::onServerStopping);
        gameBus.addListener(SupplyConvoyManager::onEntityJoinLevel);
        gameBus.addListener(EventPriority.LOW, SupplyConvoyManager::onBlockPlace);
        gameBus.addListener(EventPriority.LOW, SupplyConvoyManager::onBlockBreak);
        gameBus.addListener(EventPriority.LOW, SupplyConvoyManager::onExplosionDetonate);
        gameBus.addListener(SupplyConvoyManager::onServerTickPost);

        // Phase 4: Base Power Grid, MFFS 4-gate + core mini-dome shields, HQ smart minefields, CBC/TaCZ turrets, B1 AE2, Helipad
        // Pure /starfall command control (ZERO terminal right-click handlers until Phase 10)
        gameBus.addListener(EventPriority.LOWEST, DefenseManager::onServerStarted);
        gameBus.addListener(DefenseManager::onServerStopping);
        gameBus.addListener(DefenseManager::onServerTickPost);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onEntityInteract);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onEntityInteractSpecific);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onAttackEntity);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onRightClickBlock);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onRightClickItem);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onLeftClickBlock);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onBlockBreak);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onBlockPlace);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onBlockDrops);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onLivingDrops);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onExplosionDetonate);
        gameBus.addListener(EventPriority.HIGHEST, CbcTurretService::onPistonPre);
        gameBus.addListener(TaczTurretService::onEntityJoinLevel);
        gameBus.addListener(EventPriority.HIGHEST, TaczTurretService::onAttackEntity);
        gameBus.addListener(EventPriority.HIGHEST, TaczTurretService::onEntityInteract);
        gameBus.addListener(EventPriority.HIGHEST, TaczTurretService::onEntityInteractSpecific);
        gameBus.addListener(EventPriority.HIGHEST, TaczTurretService::onLivingDrops);
        gameBus.addListener(EventPriority.HIGH, MffsShieldService::onBlockBreak);
        gameBus.addListener(EventPriority.HIGH, MffsShieldService::onRightClickBlock);
        gameBus.addListener(EventPriority.HIGH, MffsShieldService::onExplosionDetonate);
        gameBus.addListener(EventPriority.HIGH, MffsShieldService::onPistonPre);
        gameBus.addListener(EventPriority.HIGH, SmartMinefieldService::onBlockBreak);
        gameBus.addListener(EventPriority.HIGH, SmartMinefieldService::onExplosionDetonate);
        gameBus.addListener(EventPriority.HIGH, SmartMinefieldService::onPistonPre);
        gameBus.addListener(EventPriority.HIGH, Ae2AndHelipadService::onBlockBreak);
        gameBus.addListener(EventPriority.HIGH, Ae2AndHelipadService::onRightClickBlock);
        gameBus.addListener(EventPriority.HIGH, Ae2AndHelipadService::onExplosionDetonate);
        gameBus.addListener(EventPriority.HIGH, Ae2AndHelipadService::onPistonPre);

        // Phase 5: Single-soldier tactical companions, 5 base specialist merchants, 6 class rigs & smart refill
        gameBus.addListener(EventPriority.LOWEST, CompanionAndMerchantManager::onServerStarted);
        gameBus.addListener(CompanionAndMerchantManager::onServerStopping);
        gameBus.addListener(CompanionAndMerchantManager::onServerTickPost);
        gameBus.addListener(EventPriority.HIGH, CompanionAndMerchantManager::onEntityJoinLevel);
        gameBus.addListener(ClassLoadoutAndRefillService::onPlayerLoggedIn);
        gameBus.addListener(ClassLoadoutAndRefillService::onPlayerRespawn);
        gameBus.addListener(EventPriority.HIGH, ClassLoadoutAndRefillService::onLivingDamagePre);
        gameBus.addListener(EventPriority.HIGHEST, CompanionAiService::onEntityInteract);
        gameBus.addListener(EventPriority.HIGHEST, CompanionAiService::onEntityInteractSpecific);
        gameBus.addListener(EventPriority.HIGHEST, CompanionAiService::onAttackEntity);
        gameBus.addListener(EventPriority.HIGHEST, CompanionAiService::onLivingDamagePre);
        gameBus.addListener(EventPriority.HIGHEST, CompanionAiService::onEntityHurtByGunPre);
        gameBus.addListener(EventPriority.LOW, CompanionAiService::onEntityHurtByGunPreVehicleSplash);
        gameBus.addListener(EventPriority.HIGH, CompanionAiService::onEntityHurtByGunPost);
        gameBus.addListener(EventPriority.HIGH, CompanionAiService::onEntityKillByGun);
        gameBus.addListener(EventPriority.HIGH, CompanionAiService::onAmmoHitBlock);
        gameBus.addListener(EventPriority.HIGHEST, CompanionAiService::onLivingDrops);
        gameBus.addListener(EventPriority.HIGH, CompanionAiService::onLivingDeath);
        gameBus.addListener(EventPriority.HIGH, CompanionAiService::onProjectileImpact);
        gameBus.addListener(EventPriority.HIGH, CompanionAiService::onExplosionDetonate);
        gameBus.addListener(EventPriority.HIGHEST, BaseMerchantService::onEntityInteract);
        gameBus.addListener(EventPriority.HIGHEST, BaseMerchantService::onEntityInteractSpecific);
        gameBus.addListener(EventPriority.HIGHEST, BaseMerchantService::onAttackEntity);
        gameBus.addListener(EventPriority.HIGHEST, BaseMerchantService::onLivingDamagePre);
        gameBus.addListener(EventPriority.HIGHEST, BaseMerchantService::onLivingDrops);

        // Phase 6: AI Warfront Team-Battle, Weather Disasters, Blood Moon & Tri-Domain Frontline Sieges
        gameBus.addListener(EventPriority.LOWEST, WarfrontManager::onServerStarted);
        gameBus.addListener(WarfrontManager::onServerStopping);
        gameBus.addListener(WarfrontManager::onServerTickPost);
        gameBus.addListener(EventPriority.HIGH, WarfrontManager::onEntityJoinLevel);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onEntityInteract);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onEntityInteractSpecific);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onEntityMount);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onAttackEntity);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onLivingDamagePre);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onEntityHurtByGunPre);
        gameBus.addListener(EventPriority.HIGHEST, WarfrontManager::onLivingDrops);
        gameBus.addListener(EventPriority.HIGH, WarfrontManager::onLivingDeath);
        gameBus.addListener(EventPriority.HIGH, WarfrontManager::onBlockBreak);
        gameBus.addListener(EventPriority.HIGH, WarfrontManager::onExplosionDetonate);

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

        gameBus.addListener(SpawnSuppressionHandler::onServerStarted);
        gameBus.addListener(SpawnSuppressionHandler::onFinalizeSpawn);
        gameBus.addListener(EventPriority.HIGHEST, SpawnSuppressionHandler::onEntityJoinLevel);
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
        var registrar = event.registrar("1");
        registrar.playToClient(
                SyncDownedStatePayload.TYPE,
                SyncDownedStatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallDownedClientState.applyPayload(payload))
        );
        registrar.playToClient(
                S2CHammerStatePayload.TYPE,
                S2CHammerStatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallConstructionClientState.applyHammerState(payload))
        );
        registrar.playToClient(
                S2CDamagedGhostsPayload.TYPE,
                S2CDamagedGhostsPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallConstructionClientState.applyDamagedGhosts(payload))
        );
        registrar.playToServer(
                C2SHammerModePayload.TYPE,
                C2SHammerModePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof net.minecraft.server.level.ServerPlayer sp) {
                        RepairHammerService.handleModePacket(sp, payload);
                    }
                })
        );
        registrar.playToClient(
                S2CShovelStatePayload.TYPE,
                S2CShovelStatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallConstructionClientState.applyShovelState(payload))
        );
        registrar.playToServer(
                C2SShovelActionPayload.TYPE,
                C2SShovelActionPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> {
                    if (context.player() instanceof net.minecraft.server.level.ServerPlayer sp) {
                        SapperToolService.handleShovelAction(sp, payload);
                    }
                })
        );
        registrar.playToClient(
                S2CCarryStatePayload.TYPE,
                S2CCarryStatePayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallLogisticsClientState.applyCarryState(payload))
        );
        registrar.playToClient(
                S2CVehicleCargoPayload.TYPE,
                S2CVehicleCargoPayload.STREAM_CODEC,
                (payload, context) -> context.enqueueWork(() -> StarfallLogisticsClientState.applyVehicleCargo(payload))
        );
    }
}
