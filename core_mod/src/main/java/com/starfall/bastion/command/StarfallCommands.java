package com.starfall.bastion.command;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.starfall.bastion.building.BlueprintManifest;
import com.starfall.bastion.building.BuildingEngineManager;
import com.starfall.bastion.building.NbtBlueprintCache;
import com.starfall.bastion.building.Phase1WorldSelftest;
import com.starfall.bastion.building.StructureRegistry;
import com.starfall.bastion.companion.BaseMerchantService;
import com.starfall.bastion.companion.ClassLoadoutAndRefillService;
import com.starfall.bastion.companion.CompanionAiService;
import com.starfall.bastion.companion.CompanionAndMerchantManager;
import com.starfall.bastion.companion.CompanionAndMerchantStore;
import com.starfall.bastion.companion.CompanionConfig;
import com.starfall.bastion.companion.MerchantConfig;
import com.starfall.bastion.companion.Phase5WorldSelftest;
import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.construction.FrontlineCorridorLogic;
import com.starfall.bastion.construction.Phase2WorldSelftest;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.core.DownedLogic;
import com.starfall.bastion.core.RecipeFilterService;
import com.starfall.bastion.core.SitePlanner;
import com.starfall.bastion.core.StarfallUpdateChecker;
import com.starfall.bastion.defense.Ae2AndHelipadService;
import com.starfall.bastion.defense.CbcTurretService;
import com.starfall.bastion.defense.DefenseConfig;
import com.starfall.bastion.defense.DefenseManager;
import com.starfall.bastion.defense.DefenseStore;
import com.starfall.bastion.defense.DefenseTargetingLogic;
import com.starfall.bastion.defense.MffsShieldService;
import com.starfall.bastion.defense.Phase4WorldSelftest;
import com.starfall.bastion.defense.PowerGridLogic;
import com.starfall.bastion.defense.SmartMinefieldService;
import com.starfall.bastion.defense.TaczTurretService;
import com.starfall.bastion.logistics.FleetPolicyLogic;
import com.starfall.bastion.logistics.LogisticsConfig;
import com.starfall.bastion.logistics.LogisticsStore;
import com.starfall.bastion.logistics.OutpostLogisticsLogic;
import com.starfall.bastion.logistics.Phase3WorldSelftest;
import com.starfall.bastion.logistics.PhysicalCargoCarryService;
import com.starfall.bastion.logistics.PlayerFleetService;
import com.starfall.bastion.logistics.SupplyConvoyManager;
import com.starfall.bastion.network.S2CCarryStatePayload;
import com.starfall.bastion.registry.StarfallRegistry;
import com.starfall.bastion.state.CampaignPhase;
import com.starfall.bastion.state.CampaignSavedData;
import com.starfall.bastion.state.CitadelAnchor;
import com.starfall.bastion.state.DifficultyId;
import com.starfall.bastion.state.SiteAnchor;
import com.starfall.bastion.state.TerrainMode;
import com.starfall.bastion.warfront.OutpostContestAndContractService;
import com.starfall.bastion.warfront.Phase6WorldSelftest;
import com.starfall.bastion.warfront.WarfrontConfig;
import com.starfall.bastion.warfront.WarfrontDirectorLogic;
import com.starfall.bastion.warfront.WarfrontManager;
import com.starfall.bastion.warfront.WarfrontStore;
import com.starfall.bastion.warfront.WeatherAndBloodMoonService;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.animal.Cow;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Phantom;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.damagesource.DamageContainer;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.living.FinalizeSpawnEvent;
import net.neoforged.neoforge.event.entity.living.LivingDamageEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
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
import java.util.UUID;

/**
 * Unified /starfall Brigadier command tree (zero legacy filler commands).
 */
public final class StarfallCommands {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Logger LOGGER = LoggerFactory.getLogger("StarfallSelftest");

    private static PendingPart1 pendingPart1 = null;

    private static final class PendingPart1 {
        final CommandSourceStack src;
        final List<Map<String, Object>> checks;
        boolean allPass;
        int ticksWaited = 0;

        PendingPart1(CommandSourceStack src, List<Map<String, Object>> checks, boolean allPass) {
            this.src = src;
            this.checks = checks;
            this.allPass = allPass;
        }
    }

    private StarfallCommands() {}

    public static void onRegisterCommands(RegisterCommandsEvent event) {
        CommandDispatcher<CommandSourceStack> d = event.getDispatcher();
        d.register(
                Commands.literal("starfall")
                        .then(Commands.literal("status").executes(ctx -> cmdStatus(ctx.getSource())))
                        .then(Commands.literal("reload")
                                .requires(s -> s.hasPermission(2))
                                .executes(ctx -> cmdReload(ctx.getSource())))
                        .then(Commands.literal("update")
                                .then(Commands.literal("check").executes(ctx -> cmdUpdateCheck(ctx.getSource()))))
                        .then(Commands.literal("site")
                                .then(Commands.literal("reroll")
                                        .executes(ctx -> cmdSiteReroll(ctx.getSource(), null))
                                        .then(Commands.argument("mode", StringArgumentType.word())
                                                .executes(ctx -> cmdSiteReroll(ctx.getSource(), StringArgumentType.getString(ctx, "mode")))))
                                .then(Commands.literal("difficulty")
                                        .then(Commands.argument("level", StringArgumentType.word())
                                                .executes(ctx -> cmdSiteDifficulty(ctx.getSource(), StringArgumentType.getString(ctx, "level")))))
                                .then(Commands.literal("confirm")
                                        .executes(ctx -> cmdSiteConfirm(ctx.getSource()))))
                        .then(Commands.literal("core")
                                .then(Commands.literal("start").executes(ctx -> cmdCoreAction(ctx.getSource(), "start")))
                                .then(Commands.literal("pause").executes(ctx -> cmdCoreAction(ctx.getSource(), "pause")))
                                .then(Commands.literal("resume").executes(ctx -> cmdCoreAction(ctx.getSource(), "resume")))
                                .then(Commands.literal("status").executes(ctx -> cmdStatus(ctx.getSource())))
                                .then(Commands.literal("damage")
                                        .requires(s -> s.hasPermission(2))
                                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 100000))
                                                .executes(ctx -> cmdCoreDamage(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "amount"))))))
                        .then(Commands.literal("ledger")
                                .executes(ctx -> cmdLedger(ctx.getSource()))
                                .then(Commands.literal("grant")
                                        .requires(s -> s.hasPermission(2))
                                        .then(Commands.argument("resource", StringArgumentType.word())
                                                .then(Commands.argument("target", EntityArgument.player())
                                                        .then(Commands.argument("amount", LongArgumentType.longArg(1, 10_000_000L))
                                                                .executes(ctx -> cmdLedgerGrant(
                                                                        ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "resource"),
                                                                        EntityArgument.getPlayer(ctx, "target"),
                                                                        LongArgumentType.getLong(ctx, "amount"))))))))
                        .then(Commands.literal("pay")
                                .then(Commands.argument("target", EntityArgument.player())
                                        .then(Commands.argument("amount", LongArgumentType.longArg(1, 10_000_000L))
                                                .executes(ctx -> cmdPay(
                                                        ctx.getSource(),
                                                        EntityArgument.getPlayer(ctx, "target"),
                                                        LongArgumentType.getLong(ctx, "amount"))))))
                        .then(Commands.literal("treasury")
                                .then(Commands.literal("deposit")
                                        .then(Commands.argument("amount", LongArgumentType.longArg(1, 10_000_000L))
                                                .executes(ctx -> cmdTreasury(ctx.getSource(), true, LongArgumentType.getLong(ctx, "amount")))))
                                .then(Commands.literal("withdraw")
                                        .then(Commands.argument("amount", LongArgumentType.longArg(1, 10_000_000L))
                                                .executes(ctx -> cmdTreasury(ctx.getSource(), false, LongArgumentType.getLong(ctx, "amount"))))))
                        .then(Commands.literal("giveup").executes(ctx -> cmdGiveup(ctx.getSource())))
                        .then(Commands.literal("drop").executes(ctx -> cmdDrop(ctx.getSource())))
                        .then(Commands.literal("kit").executes(ctx -> cmdKit(ctx.getSource())))
                        .then(Commands.literal("crates").executes(ctx -> cmdCrates(ctx.getSource())))
                        .then(Commands.literal("corridor").executes(ctx -> cmdCorridor(ctx.getSource())))
                        .then(Commands.literal("struct")
                                .then(Commands.literal("list").executes(ctx -> cmdStructList(ctx.getSource())))
                                .then(Commands.literal("sealcheck").executes(ctx -> cmdStructSealCheck(ctx.getSource())))
                                .then(Commands.literal("info")
                                        .then(Commands.argument("id", StringArgumentType.greedyString())
                                                .executes(ctx -> cmdStructInfo(ctx.getSource(), StringArgumentType.getString(ctx, "id")))))
                                .then(Commands.literal("upgrade")
                                        .requires(s -> s.hasPermission(2))
                                        .then(Commands.argument("slotId", StringArgumentType.word())
                                                .then(Commands.argument("tier", IntegerArgumentType.integer(0, 5))
                                                        .executes(ctx -> cmdStructUpgrade(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "slotId"),
                                                                IntegerArgumentType.getInteger(ctx, "tier"),
                                                                "instant"))
                                                        .then(Commands.argument("mode", StringArgumentType.word())
                                                                .executes(ctx -> cmdStructUpgrade(
                                                                        ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "slotId"),
                                                                        IntegerArgumentType.getInteger(ctx, "tier"),
                                                                        StringArgumentType.getString(ctx, "mode")))))))
                                .then(Commands.literal("materialize")
                                        .requires(s -> s.hasPermission(2))
                                        .executes(ctx -> cmdStructMaterialize(ctx.getSource(), "all"))
                                        .then(Commands.argument("target", StringArgumentType.greedyString())
                                                .executes(ctx -> cmdStructMaterialize(ctx.getSource(), StringArgumentType.getString(ctx, "target"))))))
                        .then(Commands.literal("debug")
                                .requires(s -> s.hasPermission(2))
                                .then(Commands.literal("mobs")
                                        .then(Commands.argument("mode", StringArgumentType.word())
                                                .executes(ctx -> cmdDebugMobs(ctx.getSource(), StringArgumentType.getString(ctx, "mode"))))))
                        .then(Commands.literal("selftest")
                                .requires(s -> s.hasPermission(2))
                                .then(Commands.literal("phase0")
                                        .executes(ctx -> cmdSelftestPhase0(ctx.getSource(), "part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> cmdSelftestPhase0(ctx.getSource(), StringArgumentType.getString(ctx, "stage")))))
                                .then(Commands.literal("phase1")
                                        .executes(ctx -> Phase1WorldSelftest.start(ctx.getSource(), "part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> Phase1WorldSelftest.start(ctx.getSource(), StringArgumentType.getString(ctx, "stage")))))
                                .then(Commands.literal("phase2")
                                        .executes(ctx -> Phase2WorldSelftest.start(ctx.getSource(), "part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> Phase2WorldSelftest.start(ctx.getSource(), StringArgumentType.getString(ctx, "stage")))))
                                .then(Commands.literal("phase3")
                                        .executes(ctx -> Phase3WorldSelftest.start(ctx.getSource(), "plains_part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> Phase3WorldSelftest.start(ctx.getSource(), StringArgumentType.getString(ctx, "stage")))))
                                .then(Commands.literal("phase4")
                                        .executes(ctx -> Phase4WorldSelftest.start(ctx.getSource(), "plains_part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> Phase4WorldSelftest.start(ctx.getSource(), StringArgumentType.getString(ctx, "stage")))))
                                .then(Commands.literal("phase5")
                                        .executes(ctx -> Phase5WorldSelftest.start(ctx.getSource(), "plains_part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> Phase5WorldSelftest.start(ctx.getSource(), StringArgumentType.getString(ctx, "stage")))))
                                .then(Commands.literal("phase6")
                                        .executes(ctx -> Phase6WorldSelftest.start(ctx.getSource(), "plains_part1"))
                                        .then(Commands.argument("stage", StringArgumentType.word())
                                                .executes(ctx -> Phase6WorldSelftest.start(ctx.getSource(), StringArgumentType.getString(ctx, "stage"))))))
                        .then(Commands.literal("squad")
                                .executes(ctx -> cmdSquadStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdSquadStatus(ctx.getSource())))
                                .then(Commands.literal("order")
                                        .then(Commands.argument("order", StringArgumentType.word())
                                                .executes(ctx -> cmdSquadOrder(ctx.getSource(), StringArgumentType.getString(ctx, "order"), ""))))
                                .then(Commands.literal("assault")
                                        .then(Commands.argument("outpostId", StringArgumentType.word())
                                                .executes(ctx -> cmdSquadOrder(ctx.getSource(), "assault", StringArgumentType.getString(ctx, "outpostId")))))
                                .then(Commands.literal("spearhead")
                                        .executes(ctx -> cmdSquadSpearhead(ctx.getSource(), ""))
                                        .then(Commands.argument("outpostId", StringArgumentType.word())
                                                .executes(ctx -> cmdSquadSpearhead(ctx.getSource(), StringArgumentType.getString(ctx, "outpostId")))))
                                .then(Commands.literal("boost_spearhead")
                                        .executes(ctx -> cmdSquadBoostSpearhead(ctx.getSource()))))
                        .then(Commands.literal("weather")
                                .executes(ctx -> cmdWeatherStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdWeatherStatus(ctx.getSource())))
                                .then(Commands.literal("trigger")
                                        .requires(s -> s.hasPermission(2))
                                        .then(Commands.argument("kind", StringArgumentType.word())
                                                .executes(ctx -> cmdWeatherTrigger(ctx.getSource(), StringArgumentType.getString(ctx, "kind"))))))
                        .then(Commands.literal("bloodmoon")
                                .executes(ctx -> cmdBloodMoonStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdBloodMoonStatus(ctx.getSource())))
                                .then(Commands.literal("trigger")
                                        .requires(s -> s.hasPermission(2))
                                        .executes(ctx -> cmdBloodMoonTrigger(ctx.getSource())))
                                .then(Commands.literal("stop")
                                        .requires(s -> s.hasPermission(2))
                                        .executes(ctx -> cmdBloodMoonStop(ctx.getSource()))))
                        .then(Commands.literal("outpost")
                                .executes(ctx -> cmdOutpostStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdOutpostStatus(ctx.getSource())))
                                .then(Commands.literal("heat").executes(ctx -> cmdOutpostStatus(ctx.getSource()))))
                        .then(Commands.literal("contract")
                                .executes(ctx -> cmdContractStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdContractStatus(ctx.getSource())))
                                .then(Commands.literal("accept")
                                        .then(Commands.argument("type", StringArgumentType.word())
                                                .executes(ctx -> cmdContractAccept(ctx.getSource(), StringArgumentType.getString(ctx, "type")))))
                                .then(Commands.literal("abandon")
                                        .executes(ctx -> cmdContractAbandon(ctx.getSource()))))
                        .then(Commands.literal("guard")
                                .executes(ctx -> cmdGuardStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdGuardStatus(ctx.getSource())))
                                .then(Commands.literal("hire")
                                        .then(Commands.argument("role", StringArgumentType.word())
                                                .executes(ctx -> cmdGuardHire(ctx.getSource(), StringArgumentType.getString(ctx, "role")))))
                                .then(Commands.literal("dismiss")
                                        .then(Commands.argument("target", StringArgumentType.word())
                                                .executes(ctx -> cmdGuardDismiss(ctx.getSource(), StringArgumentType.getString(ctx, "target")))))
                                .then(Commands.literal("follow").executes(ctx -> cmdGuardOrder(ctx.getSource(), CompanionAndMerchantStore.CompanionOrder.FOLLOW)))
                                .then(Commands.literal("hold").executes(ctx -> cmdGuardOrder(ctx.getSource(), CompanionAndMerchantStore.CompanionOrder.HOLD)))
                                .then(Commands.literal("recall").executes(ctx -> cmdGuardRecall(ctx.getSource())))
                                .then(Commands.literal("transfer")
                                        .then(Commands.argument("id", StringArgumentType.word())
                                                .then(Commands.argument("player", EntityArgument.player())
                                                        .executes(ctx -> cmdGuardTransfer(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "id"),
                                                                EntityArgument.getPlayer(ctx, "player")))))))
                        .then(Commands.literal("shop")
                                .executes(ctx -> cmdShopList(ctx.getSource(), "gunsmith"))
                                .then(Commands.literal("list")
                                        .then(Commands.argument("merchant", StringArgumentType.word())
                                                .executes(ctx -> cmdShopList(ctx.getSource(), StringArgumentType.getString(ctx, "merchant")))))
                                .then(Commands.literal("buy")
                                        .then(Commands.argument("merchant", StringArgumentType.word())
                                                .then(Commands.argument("offer", StringArgumentType.word())
                                                        .executes(ctx -> cmdShopBuy(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "merchant"),
                                                                StringArgumentType.getString(ctx, "offer"))))))
                                .then(Commands.literal("refill").executes(ctx -> cmdShopRefill(ctx.getSource())))
                                .then(Commands.literal("heal").executes(ctx -> cmdShopHeal(ctx.getSource()))))
                        .then(Commands.literal("class")
                                .executes(ctx -> cmdClassStatus(ctx.getSource()))
                                .then(Commands.literal("list").executes(ctx -> cmdClassList(ctx.getSource())))
                                .then(Commands.literal("status").executes(ctx -> cmdClassStatus(ctx.getSource())))
                                .then(Commands.argument("classId", StringArgumentType.word())
                                        .executes(ctx -> cmdClassSwitch(ctx.getSource(), StringArgumentType.getString(ctx, "classId")))))
                        .then(Commands.literal("power")
                                .executes(ctx -> cmdPowerStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdPowerStatus(ctx.getSource())))
                                .then(Commands.literal("reboot").executes(ctx -> cmdPowerReboot(ctx.getSource())))
                                .then(Commands.literal("battery").executes(ctx -> cmdPowerBattery(ctx.getSource())))
                                .then(Commands.literal("shed")
                                        .then(Commands.argument("system", StringArgumentType.word())
                                                .then(Commands.argument("state", StringArgumentType.word())
                                                        .executes(ctx -> cmdPowerShed(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "system"),
                                                                StringArgumentType.getString(ctx, "state"))))))
                                .then(Commands.literal("blackout")
                                        .requires(s -> s.hasPermission(2))
                                        .then(Commands.argument("seconds", IntegerArgumentType.integer(1, 600))
                                                .executes(ctx -> cmdPowerBlackout(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "seconds"))))))
                        .then(Commands.literal("defense")
                                .executes(ctx -> cmdDefenseStatus(ctx.getSource()))
                                .then(Commands.literal("status").executes(ctx -> cmdDefenseStatus(ctx.getSource())))
                                .then(Commands.literal("mffs")
                                        .executes(ctx -> cmdDefenseMffs(ctx.getSource(), "status"))
                                        .then(Commands.argument("action", StringArgumentType.word())
                                                .executes(ctx -> cmdDefenseMffs(ctx.getSource(), StringArgumentType.getString(ctx, "action")))))
                                .then(Commands.literal("minefield")
                                        .executes(ctx -> cmdDefenseMinefield(ctx.getSource(), "status"))
                                        .then(Commands.argument("action", StringArgumentType.word())
                                                .executes(ctx -> cmdDefenseMinefield(ctx.getSource(), StringArgumentType.getString(ctx, "action")))))
                                .then(Commands.literal("turret")
                                        .executes(ctx -> cmdDefenseTurretStatus(ctx.getSource()))
                                        .then(Commands.literal("status").executes(ctx -> cmdDefenseTurretStatus(ctx.getSource())))
                                        .then(Commands.literal("mode")
                                                .then(Commands.argument("mode", StringArgumentType.word())
                                                        .executes(ctx -> cmdDefenseTurretMode(ctx.getSource(), StringArgumentType.getString(ctx, "mode")))))
                                        .then(Commands.literal("deploy")
                                                .requires(s -> s.hasPermission(2))
                                                .executes(ctx -> cmdDefenseTurretDeploy(ctx.getSource(), "hq", ""))
                                                .then(Commands.argument("zone", StringArgumentType.word())
                                                        .executes(ctx -> cmdDefenseTurretDeploy(ctx.getSource(), StringArgumentType.getString(ctx, "zone"), ""))
                                                        .then(Commands.argument("gunId", StringArgumentType.greedyString())
                                                                .executes(ctx -> cmdDefenseTurretDeploy(
                                                                        ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "zone"),
                                                                        StringArgumentType.getString(ctx, "gunId"))))))
                                        .then(Commands.literal("reclaim")
                                                .requires(s -> s.hasPermission(2))
                                                .then(Commands.argument("turretId", StringArgumentType.word())
                                                        .executes(ctx -> cmdDefenseTurretReclaim(ctx.getSource(), StringArgumentType.getString(ctx, "turretId"))))))
                                .then(Commands.literal("cbc")
                                        .executes(ctx -> cmdDefenseCbcStatus(ctx.getSource()))
                                        .then(Commands.literal("status").executes(ctx -> cmdDefenseCbcStatus(ctx.getSource())))
                                        .then(Commands.literal("reassemble")
                                                .requires(s -> s.hasPermission(2))
                                                .executes(ctx -> cmdDefenseCbcReassemble(ctx.getSource())))
                                        .then(Commands.literal("role")
                                                .requires(s -> s.hasPermission(2))
                                                .then(Commands.argument("turretId", StringArgumentType.word())
                                                        .then(Commands.argument("role", StringArgumentType.word())
                                                                .executes(ctx -> cmdDefenseCbcRole(
                                                                        ctx.getSource(),
                                                                        StringArgumentType.getString(ctx, "turretId"),
                                                                        StringArgumentType.getString(ctx, "role")))))))
                                .then(Commands.literal("ae2").executes(ctx -> cmdDefenseAe2Status(ctx.getSource())))
                                .then(Commands.literal("helipad").executes(ctx -> cmdDefenseHelipadStatus(ctx.getSource()))))
                        .then(Commands.literal("logistics")
                                .then(Commands.literal("status").executes(ctx -> cmdLogisticsStatus(ctx.getSource())))
                                .then(Commands.literal("take_upkeep").executes(ctx -> cmdLogisticsTakeUpkeep(ctx.getSource())))
                                .then(Commands.literal("claim")
                                        .executes(ctx -> cmdLogisticsClaim(ctx.getSource(), "ingots", 16))
                                        .then(Commands.argument("kind", StringArgumentType.word())
                                                .executes(ctx -> cmdLogisticsClaim(ctx.getSource(), StringArgumentType.getString(ctx, "kind"), 1))
                                                .then(Commands.argument("count", IntegerArgumentType.integer(1, 256))
                                                        .executes(ctx -> cmdLogisticsClaim(
                                                                ctx.getSource(),
                                                                StringArgumentType.getString(ctx, "kind"),
                                                                IntegerArgumentType.getInteger(ctx, "count")))))))
                        .then(Commands.literal("convoy")
                                .then(Commands.literal("status").executes(ctx -> cmdConvoyStatus(ctx.getSource())))
                                .then(Commands.literal("expand").executes(ctx -> cmdConvoyExpand(ctx.getSource())))
                                .then(Commands.literal("dispatch")
                                        .then(Commands.argument("outpostId", StringArgumentType.word())
                                                .executes(ctx -> cmdConvoyDispatch(ctx.getSource(), StringArgumentType.getString(ctx, "outpostId")))))
                                .then(Commands.literal("recall")
                                        .then(Commands.argument("convoyId", StringArgumentType.word())
                                                .executes(ctx -> cmdConvoyRecall(ctx.getSource(), StringArgumentType.getString(ctx, "convoyId"))))))
                        .then(Commands.literal("fleet")
                                .then(Commands.literal("status").executes(ctx -> cmdFleetStatus(ctx.getSource())))
                                .then(Commands.literal("tow")
                                        .executes(ctx -> cmdFleetTow(ctx.getSource(), "nearest"))
                                        .then(Commands.argument("target", StringArgumentType.word())
                                                .executes(ctx -> cmdFleetTow(ctx.getSource(), StringArgumentType.getString(ctx, "target"))))))
        );
    }

    private static int cmdDebugMobs(CommandSourceStack src, String mode) {
        String norm = mode == null ? "" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        if ("off".equals(norm) || "disable".equals(norm) || "false".equals(norm)) {
            com.starfall.bastion.core.SpawnSuppressionHandler.setRuntimeHostileOverride(Boolean.TRUE);
            int purged = com.starfall.bastion.core.SpawnSuppressionHandler.purgeHostileMobs(src.getServer().overworld());
            src.sendSuccess(() -> Component.literal("§a[測試靜音] §f已全面關閉所有原版敵對怪物生成（並清除場上 " + purged + " 隻敵對怪；可用 /starfall debug mobs on 恢復）。"), true);
            return 1;
        }
        if ("on".equals(norm) || "enable".equals(norm) || "true".equals(norm)) {
            com.starfall.bastion.core.SpawnSuppressionHandler.setRuntimeHostileOverride(Boolean.FALSE);
            src.sendSuccess(() -> Component.literal("§e[戰況恢復] §f已恢復依戰役階段生怪（僅於 STAGING/PAUSED 凍結自然敵怪）。"), true);
            return 1;
        }
        if ("config".equals(norm) || "reset".equals(norm)) {
            com.starfall.bastion.core.SpawnSuppressionHandler.setRuntimeHostileOverride(null);
            boolean active = com.starfall.bastion.core.SpawnSuppressionHandler.isSuppressingHostileMonsters();
            int purged = active ? com.starfall.bastion.core.SpawnSuppressionHandler.purgeHostileMobs(src.getServer().overworld()) : 0;
            src.sendSuccess(() -> Component.literal("§b[生怪設定] §f已重設為跟隨 spawns.json（目前封鎖敵怪=" + active + (purged > 0 ? "，已清除 " + purged + " 隻" : "") + "）。"), true);
            return 1;
        }
        src.sendFailure(Component.literal("用法：/starfall debug mobs <off|on|config>"));
        return 0;
    }

    private static int cmdStatus(CommandSourceStack src) {
        MinecraftServer srv = src.getServer();
        CampaignSavedData data = CampaignSavedData.get(srv.overworld());
        SiteAnchor hq = data.getHqAnchor();
        CitadelAnchor cit = data.getCitadelAnchor();
        String hqStr = hq == null ? "未定" : String.format("(%d, %d, %d)", hq.x(), hq.y(), hq.z());
        String citStr = cit == null ? "未定" : String.format("(%d, %d)", cit.x(), cit.z());
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[星殞狀態] §f階段:%s | 模式:%s | 難度:%s | Day %d | 核心:%d/%d | 快照:%d/3 | HQ:%s | Citadel:%s",
                data.getPhase().zhLabel(), data.getTerrainMode().zhLabel(), data.getDifficulty().zhLabel(),
                data.getDayNumber(), data.getCoreHp(), data.getCoreMaxHp(),
                data.getDawnSnapshots().size(), hqStr, citStr
        )), false);
        return 1;
    }

    private static int cmdReload(CommandSourceStack src) {
        MinecraftServer srv = src.getServer();
        CampaignSavedData reloadGuardData = CampaignSavedData.get(srv.overworld());
        if (reloadGuardData.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[熱重載] §f黎明回溯進行中，請稍候完成後再執行 /starfall reload。"));
            return 0;
        }
        Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
        StarfallConfig.Snapshot prevCfg = StarfallConfig.get();
        StarfallConfig.ReloadResult res = StarfallConfig.reload(cfgDir);
        if (!res.ok()) {
            src.sendFailure(Component.literal("§c[熱重載失敗] §f保留舊設定：" + String.join("; ", res.errors())));
            return 0;
        }
        BlueprintManifest.ReloadResult bpRes = NbtBlueprintCache.reload(cfgDir);
        if (!bpRes.ok()) {
            StarfallConfig.setForTest(prevCfg);
            src.sendFailure(Component.literal("§c[藍圖熱重載失敗] §f已原子回滾舊設定與藍圖快取：" + String.join("; ", bpRes.errors())));
            return 0;
        }
        int removed = RecipeFilterService.reapplyOnConfigReload(srv);
        SupplyConvoyManager.onConfigReloaded();
        DefenseManager.onConfigReloaded(srv);
        CompanionAndMerchantManager.onConfigReloaded(srv);
        WarfrontManager.onConfigReloaded(srv);
        if (com.starfall.bastion.core.SpawnSuppressionHandler.isSuppressingHostileMonsters()) {
            com.starfall.bastion.core.SpawnSuppressionHandler.purgeHostileMobs(srv.overworld());
        }
        src.sendSuccess(() -> Component.literal(String.format(
                "§a[熱重載完成] §f已重載 %s + %d 組藍圖 (%d JSON)（配方封鎖過濾 %d 條）。",
                String.join(", ", res.loadedFiles()), bpRes.templateCount(), bpRes.jsonCount(), removed
        )), true);
        return 1;
    }

    private static int cmdStructList(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null) {
            src.sendSuccess(() -> Component.literal("§7[結構註冊表] §f尚未定址生成基地結構。"), false);
            return 1;
        }
        int matCount = 0;
        for (StructureRegistry.StructureEntry e : reg.all()) {
            if (e.materialized()) matCount++;
        }
        String summary = String.format(
                "§b[結構註冊表] §fHQ:%s (%d%%, 完工:%s, 氣密:%s) | 總計 %d 項 (已實體化 %d) | 排程佇列:%d (p95=%.2fms)",
                hqs.terrainMode().zhLabel(), hqs.progressPercent(), hqs.hqBuildComplete(), hqs.wallSealPassed(),
                reg.all().size(), matCount, BuildingEngineManager.getScheduler().pendingJobCount(),
                BuildingEngineManager.getScheduler().p95TickMs()
        );
        src.sendSuccess(() -> Component.literal(summary), false);
        return 1;
    }

    private static int cmdStructSealCheck(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.HqCompoundState hqs = reg.getHqState();
        if (hqs == null) {
            src.sendFailure(Component.literal("§c尚未定址生成基地。"));
            return 0;
        }
        int gates = reg.listByKind(StructureRegistry.StructureKind.HQ_GATE).size();
        int bastions = reg.listByKind(StructureRegistry.StructureKind.HQ_BASTION).size();
        src.sendSuccess(() -> Component.literal(String.format(
                "%s[圍牆氣密檢查] §fFlood-Fill 密閉=%s | 四向城門=%d | 轉角堡壘=%d",
                hqs.wallSealPassed() ? "§a" : "§c", hqs.wallSealPassed(), gates, bastions
        )), false);
        return hqs.wallSealPassed() ? 1 : 0;
    }

    private static int cmdStructInfo(CommandSourceStack src, String id) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        StructureRegistry reg = data.getStructureRegistry();
        StructureRegistry.StructureEntry e = reg.get(id);
        if (e == null) e = reg.findBySlot(id);
        if (e == null) {
            src.sendFailure(Component.literal("§c找不到結構：" + id));
            return 0;
        }
        final StructureRegistry.StructureEntry found = e;
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[%s] §f類型:%s | 藍圖:%s | 階級:T%d->T%d | 狀態:%s (%d/%d) | 邊界:(%d,%d,%d)..(%d,%d,%d)",
                found.id(), found.kind(), found.blueprintId(), found.tier(), found.targetTier(),
                found.buildState(), found.placedBlocks(), found.totalBlocks(),
                found.minX(), found.minY(), found.minZ(), found.maxX(), found.maxY(), found.maxZ()
        )), false);
        return 1;
    }

    private static int cmdStructUpgrade(CommandSourceStack src, String slotId, int tier, String modeStr) {
        StructureRegistry.ConstructionMode mode = "progressive".equalsIgnoreCase(modeStr)
                ? StructureRegistry.ConstructionMode.PROGRESSIVE_SITE
                : StructureRegistry.ConstructionMode.INSTANT_SLICED;
        CoreCampaignManager.ActionResult res = BuildingEngineManager.upgradeTarget(
                src.getServer(), slotId, tier, mode
        );
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdCorridor(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        Vec3 p = src.getPosition();
        var eval = FrontlineCorridorLogic.evaluate(
                data.getStructureRegistry(), data.getHqAnchor(), p.x, p.z, StarfallConfig.get().construction()
        );
        if (!eval.hasAnchors()) {
            src.sendSuccess(() -> Component.literal("§7[戰線走廊] §f尚未定址建立基地。"), false);
            return 1;
        }
        src.sendSuccess(() -> Component.literal(String.format(
                "%s[戰線走廊] §f狀態:%s | 距最近友軍錨點: §e%.1fm§f (上限 %dm) | 基地內:%s",
                eval.insideCorridor() ? "§a" : "§c",
                eval.insideCorridor() ? "合法可建造" : "越界封鎖",
                eval.distanceToNearestAnchor(),
                eval.corridorHalfWidth(),
                eval.insideFriendlyBaseBounds() ? "是" : "否"
        )), false);
        return eval.insideCorridor() ? 1 : 0;
    }

    private static int cmdKit(CommandSourceStack src) {
        if (!(src.getEntity() instanceof ServerPlayer sp)) {
            src.sendFailure(Component.literal("§c僅玩家可領取預設工兵裝備。"));
            return 0;
        }
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        int granted = CoreCampaignManager.grantStarterEngineerKit(sp, data, true);
        if (granted > 0) {
            src.sendSuccess(() -> Component.literal("§a[工兵補給] §f已補齊遺失的預設工兵裝備（維修槌／工兵鍬／工兵斧）。"), false);
        } else {
            src.sendSuccess(() -> Component.literal("§7[工兵補給] §f預設工兵工具皆已在背包內。"), false);
        }
        return 1;
    }

    private static int cmdStructMaterialize(CommandSourceStack src, String target) {
        CoreCampaignManager.ActionResult res = BuildingEngineManager.materialize(src.getServer(), target);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdUpdateCheck(CommandSourceStack src) {
        MinecraftServer srv = src.getServer();
        boolean started = StarfallUpdateChecker.checkAsync(srv, res ->
                src.sendSuccess(() -> Component.literal((res.ok() ? "§b[版本檢查] §f" : "§e[版本檢查] §f") + res.message()), false));
        if (!started) {
            src.sendFailure(Component.literal("§e[版本檢查] §f正在進行版本檢查，請稍候再試。"));
            return 0;
        }
        return 1;
    }

    private static int cmdSiteReroll(CommandSourceStack src, String modeRaw) {
        TerrainMode mode = null;
        if (modeRaw != null && !modeRaw.isBlank()) {
            mode = TerrainMode.parseStrict(modeRaw);
            if (mode == null) {
                src.sendFailure(Component.literal("§c未知地形模式：" + modeRaw + "（可用：plains / mountain / sea）"));
                return 0;
            }
        }
        CoreCampaignManager.ActionResult res = CoreCampaignManager.rerollSite(src.getServer(), mode);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdSiteDifficulty(CommandSourceStack src, String levelRaw) {
        DifficultyId diff = DifficultyId.parseStrict(levelRaw);
        if (diff == null) {
            src.sendFailure(Component.literal("§c未知難度：" + levelRaw + "（可用：relaxed / standard / nightmare / apocalypse）"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = CoreCampaignManager.setDifficulty(src.getServer(), diff);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdSiteConfirm(CommandSourceStack src) {
        CoreCampaignManager.ActionResult res = CoreCampaignManager.confirmSite(src.getServer());
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdCoreAction(CommandSourceStack src, String op) {
        MinecraftServer srv = src.getServer();
        CoreCampaignManager.ActionResult res = switch (op) {
            case "start" -> CoreCampaignManager.startCampaign(srv);
            case "pause" -> CoreCampaignManager.pauseCampaign(srv);
            case "resume" -> CoreCampaignManager.resumeCampaign(srv);
            default -> new CoreCampaignManager.ActionResult(false, "未知操作");
        };
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdCoreDamage(CommandSourceStack src, int amount) {
        CoreCampaignManager.ActionResult res = CoreCampaignManager.damageCore(src.getServer(), amount);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdLedger(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        long myCredits = src.getPlayer() != null ? data.getLedger().getCredits(src.getPlayer().getUUID()) : 0L;
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[三資源帳本] §f個人信用幣: %d | 隊伍公庫信用幣: %d | 團隊科技核心: %d | 精煉合金: 100%% 實體物品/貨箱（無無線共享池）",
                myCredits, data.getLedger().getTeamTreasuryCredits(), data.getLedger().getTeamTechCores()
        )), false);
        return 1;
    }

    private static int cmdLedgerGrant(CommandSourceStack src, String resource, ServerPlayer target, long amount) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        if ("credits".equalsIgnoreCase(resource)) {
            if (data.getLedger().grantCredits(target.getUUID(), amount)) {
                data.setDirty();
                src.sendSuccess(() -> Component.literal("§a已發放 " + amount + " 戰術信用幣給 " + target.getScoreboardName()), true);
                return 1;
            }
        } else if ("tech_cores".equalsIgnoreCase(resource)) {
            if (data.getLedger().grantTechCores(amount)) {
                data.setDirty();
                src.sendSuccess(() -> Component.literal("§a已發放 " + amount + " 科技核心至團隊帳本"), true);
                return 1;
            }
        } else {
            src.sendFailure(Component.literal("§c未知資源類型：" + resource + "（可用：credits / tech_cores；精煉合金為實體物品）"));
            return 0;
        }
        return 0;
    }

    private static int cmdPay(CommandSourceStack src, ServerPlayer target, long amount) {
        ServerPlayer sender = src.getPlayer();
        if (sender == null) {
            src.sendFailure(Component.literal("§c僅玩家可執行轉帳。"));
            return 0;
        }
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        if (!data.getLedger().transferCredits(sender.getUUID(), target.getUUID(), amount)) {
            src.sendFailure(Component.literal("§c轉帳失敗（餘額不足、對象無效或金額非法）。"));
            return 0;
        }
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§a已轉帳 " + amount + " 戰術信用幣給 " + target.getScoreboardName()), false);
        target.sendSystemMessage(Component.literal("§a[轉帳] §f收到來自 " + sender.getScoreboardName() + " 的 " + amount + " 戰術信用幣。"));
        return 1;
    }

    private static int cmdTreasury(CommandSourceStack src, boolean deposit, long amount) {
        ServerPlayer sender = src.getPlayer();
        if (sender == null) {
            src.sendFailure(Component.literal("§c僅玩家可存取公庫。"));
            return 0;
        }
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        boolean ok = deposit
                ? data.getLedger().depositToTreasury(sender.getUUID(), amount)
                : data.getLedger().withdrawFromTreasury(sender.getUUID(), amount);
        if (!ok) {
            src.sendFailure(Component.literal(deposit ? "§c個人信用幣餘額不足。" : "§c隊伍公庫信用幣餘額不足。"));
            return 0;
        }
        data.setDirty();
        src.sendSuccess(() -> Component.literal(
                (deposit ? "§a已投入公庫 " : "§a已提領 ") + amount + " 信用幣（公庫餘額：" + data.getLedger().getTeamTreasuryCredits() + "）。"
        ), false);
        return 1;
    }

    private static int cmdGiveup(CommandSourceStack src) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可放棄救援。"));
            return 0;
        }
        if (!DownedAndRelicManager.giveUp(sp)) {
            src.sendFailure(Component.literal("§c你目前並非倒地狀態。"));
            return 0;
        }
        return 1;
    }

    private static int cmdDrop(CommandSourceStack src) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可放下傷員。"));
            return 0;
        }
        if (!DownedAndRelicManager.dropCarriedTeammate(sp)) {
            src.sendFailure(Component.literal("§7你目前沒有扛起任何傷員。"));
            return 0;
        }
        src.sendSuccess(() -> Component.literal("§e[救援] §f已將傷員安全放下。"), false);
        return 1;
    }

    private static int cmdCrates(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        if (data.getRelicCrates().isEmpty()) {
            src.sendSuccess(() -> Component.literal("§7[遺物箱] §f目前地圖上沒有未回收的散兵坑遺物箱。"), false);
            return 1;
        }
        StringBuilder sb = new StringBuilder("§e[散兵坑遺物箱清單]§f");
        for (CampaignSavedData.RelicCrateRecord r : data.getRelicCrates().values()) {
            sb.append(String.format("\n - %s (Day %d): (%d, %d, %d)", r.ownerName(), r.dayNumber(), r.x(), r.y(), r.z()));
        }
        src.sendSuccess(() -> Component.literal(sb.toString()), false);
        return 1;
    }

    private static void replyAction(CommandSourceStack src, CoreCampaignManager.ActionResult res) {
        if (res.ok()) {
            src.sendSuccess(() -> Component.literal("§a" + res.message()), true);
        } else {
            src.sendFailure(Component.literal("§c" + res.message()));
        }
    }

    // --- Real Isolated World Diagnostic Self-Test (used by tests_e2e/run_phase0_probe.py) ---

    private static int cmdSelftestPhase0(CommandSourceStack src, String stage) {
        MinecraftServer srv = src.getServer();
        ServerLevel ow = srv.overworld();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("stage", stage);
        report.put("worldSeed", ow.getSeed());

        List<Map<String, Object>> checks = new ArrayList<>();
        boolean allPass = true;

        if ("part1".equalsIgnoreCase(stage)) {
            allPass &= runCheck(checks, "thin_crust_worldgen", () -> verifyThinCrust(ow));
            allPass &= runCheck(checks, "recipe_filter_enforcement", () -> verifyRecipeFilter(srv));
            allPass &= runCheck(checks, "passive_spawn_suppression", () -> verifySpawnSuppression(ow));

            // Verify STAGING damage guard blocks normal damage yet lets BYPASSES_INVULNERABILITY (/kill) through
            FakePlayer stagingVictim = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeStagingKill".getBytes(StandardCharsets.UTF_8)), "ProbeStagingKill"));
            LivingDamageEvent.Pre stagingNormalDmg = new LivingDamageEvent.Pre(stagingVictim, new DamageContainer(ow.damageSources().mobAttack(stagingVictim), 10.0f));
            NeoForge.EVENT_BUS.post(stagingNormalDmg);
            LivingDamageEvent.Pre stagingKillDmg = new LivingDamageEvent.Pre(stagingVictim, new DamageContainer(ow.damageSources().genericKill(), 100.0f));
            NeoForge.EVENT_BUS.post(stagingKillDmg);
            if (stagingNormalDmg.getNewDamage() != 0.0f || stagingKillDmg.getNewDamage() <= 0.0f) {
                throw new AssertionError("STAGING damage guard failed kill bypass check: normal=" + stagingNormalDmg.getNewDamage() + ", kill=" + stagingKillDmg.getNewDamage());
            }

            // Prepare site & force-load 3x3 chunks around HQ, then continue once real server ticks promote chunks to ENTITY_TICKING
            if (!CoreCampaignManager.rerollSite(srv, TerrainMode.PLAINS).ok()
                    || !CoreCampaignManager.setDifficulty(srv, DifficultyId.NIGHTMARE).ok()
                    || !CoreCampaignManager.confirmSite(srv).ok()) {
                allPass = false;
                Map<String, Object> failItem = new LinkedHashMap<>();
                failItem.put("name", "site_core_pause_rollback_lifecycle");
                failItem.put("ok", false);
                failItem.put("error", "Site setup failed before async tick wait");
                checks.add(failItem);
                return finishSelftestReport(src, srv, stage, checks, allPass);
            }
            SiteAnchor hq = CampaignSavedData.get(ow).getHqAnchor();
            int hqCx = hq.x() >> 4;
            int hqCz = hq.z() >> 4;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    ow.setChunkForced(hqCx + dx, hqCz + dz, true);
                }
            }
            pendingPart1 = new PendingPart1(src, checks, allPass);
            return 1;
        } else if ("part2".equalsIgnoreCase(stage)) {
            allPass &= runCheck(checks, "post_restart_persistence_and_crate_drain", () -> verifyPostRestartPersistence(srv, ow));
        } else if ("worldgen_only".equalsIgnoreCase(stage)) {
            allPass &= runCheck(checks, "thin_crust_worldgen", () -> verifyThinCrust(ow));
            allPass &= runCheck(checks, "passive_spawn_suppression", () -> verifySpawnSuppression(ow));
            allPass &= runCheck(checks, "site_reroll_and_confirm", () -> {
                var r1 = CoreCampaignManager.rerollSite(srv, TerrainMode.MOUNTAIN);
                if (!r1.ok()) throw new AssertionError(r1.message());
                var r2 = CoreCampaignManager.confirmSite(srv);
                if (!r2.ok()) throw new AssertionError(r2.message());
                CampaignSavedData d = CampaignSavedData.get(ow);
                double dist = SitePlanner.horizontalDistance(d.getHqAnchor().x(), d.getHqAnchor().z(), d.getCitadelAnchor());
                int cMin = StarfallConfig.get().core().citadelMinDistance();
                int cMax = StarfallConfig.get().core().citadelMaxDistance();
                if (dist < cMin || dist > cMax) throw new AssertionError("Citadel dist out of range [" + cMin + ".." + cMax + "]: " + dist);
                return "dist=" + Math.round(dist) + ",hq=" + d.getHqAnchor();
            });
        } else {
            throw new IllegalArgumentException("Unknown selftest stage: " + stage);
        }

        return finishSelftestReport(src, srv, stage, checks, allPass);
    }

    public static void onServerTickPost(ServerTickEvent.Post event) {
        Phase1WorldSelftest.onServerTickPost(event);
        Phase2WorldSelftest.onServerTickPost(event);
        Phase3WorldSelftest.onServerTickPost(event);
        Phase4WorldSelftest.onServerTickPost(event);
        Phase5WorldSelftest.onServerTickPost(event);
        Phase6WorldSelftest.onServerTickPost(event);
        PendingPart1 p = pendingPart1;
        if (p == null) return;
        MinecraftServer srv = event.getServer();
        ServerLevel ow = srv.overworld();
        SiteAnchor hq = CampaignSavedData.get(ow).getHqAnchor();
        p.ticksWaited++;
        BlockPos probePos = hq == null ? BlockPos.ZERO : new BlockPos(hq.x() + 6, hq.y() + 1, hq.z() + 6);
        boolean chunkTicking = ow.isPositionEntityTicking(probePos);
        boolean hqPlanned = CampaignSavedData.get(ow).getStructureRegistry().getHqState() != null;
        boolean ticking = chunkTicking && hqPlanned;
        if (!ticking && p.ticksWaited < 1200) {
            return;
        }
        pendingPart1 = null;
        if (!ticking) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", "site_core_pause_rollback_lifecycle");
            item.put("ok", false);
            item.put("error", "HQ wait timed out after " + p.ticksWaited + " ticks (entityTicking=" + chunkTicking + ", hqPlanned=" + hqPlanned + ")");
            p.checks.add(item);
            p.allPass = false;
        } else {
            p.allPass &= runCheck(p.checks, "site_core_pause_rollback_lifecycle", () -> verifySiteCorePauseRollback(srv, ow));
            p.allPass &= runCheck(p.checks, "downed_revive_carry_injector_relic", () -> verifyDownedAndRelicFlow(srv, ow));
            p.allPass &= runCheck(p.checks, "loot_and_hot_reload", () -> verifyLootAndHotReload(srv, ow));
        }
        finishSelftestReport(p.src, srv, "part1", p.checks, p.allPass);
    }

    private static int finishSelftestReport(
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
            Path outPath = srv.getServerDirectory().resolve("phase0_world_report_" + stage + ".json");
            Files.writeString(outPath, GSON.toJson(report) + "\n", StandardCharsets.UTF_8);
        } catch (Exception ex) {
            src.sendFailure(Component.literal("Failed writing selftest report: " + ex.getMessage()));
            LOGGER.error("[SELFTEST_FAIL] stage={} writeError={}", stage, ex.getMessage());
            return 0;
        }

        if (allPass) {
            String msg = "[SELFTEST_PASS] stage=" + stage + " checks=" + checks.size();
            src.sendSuccess(() -> Component.literal(msg), false);
            LOGGER.info(msg);
            return 1;
        } else {
            String msg = "[SELFTEST_FAIL] stage=" + stage;
            src.sendFailure(Component.literal(msg));
            LOGGER.error(msg);
            return 0;
        }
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

    private static String verifyThinCrust(ServerLevel ow) {
        int minY = ow.getMinBuildHeight();
        ow.getChunk(0, 0);
        int bedrockAt48 = 0;
        int bedrockAtNeg64 = 0;
        for (int dx = -16; dx <= 16; dx += 16) {
            for (int dz = -16; dz <= 16; dz += 16) {
                ow.getChunk(dx >> 4, dz >> 4);
                if (ow.getBlockState(new BlockPos(dx, 48, dz)).is(Blocks.BEDROCK)) bedrockAt48++;
                if (ow.getBlockState(new BlockPos(dx, -64, dz)).is(Blocks.BEDROCK)) bedrockAtNeg64++;
            }
        }
        String b47 = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(new BlockPos(0, 47, 0)).getBlock()).toString();
        String b48 = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(new BlockPos(0, 48, 0)).getBlock()).toString();
        String b52 = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(new BlockPos(0, 52, 0)).getBlock()).toString();
        String bNeg64 = BuiltInRegistries.BLOCK.getKey(ow.getBlockState(new BlockPos(0, -64, 0)).getBlock()).toString();
        int surf0 = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 0, 0);
        if (bedrockAt48 < 9) {
            throw new AssertionError("Missing bedrock at y=48 (" + bedrockAt48 + "/9); minBuild=" + minY
                    + " b[-64]=" + bNeg64 + " b[47]=" + b47 + " b[48]=" + b48 + " b[52]=" + b52 + " surf=" + surf0 + " bedrockAt-64=" + bedrockAtNeg64);
        }
        int caveAirCount = 0;
        for (int dx = -16; dx <= 16; dx += 16) {
            for (int dz = -16; dz <= 16; dz += 16) {
                int surf = ow.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, dx, dz);
                for (int y = 49; y <= Math.min(54, surf - 2); y++) {
                    if (ow.getBlockState(new BlockPos(dx, y, dz)).isAir()) {
                        caveAirCount++;
                    }
                }
            }
        }
        if (caveAirCount > 0) {
            throw new AssertionError("Found underground cave air blocks below crust: " + caveAirCount);
        }
        return "minBuild=" + minY + ",bedrock48=" + bedrockAt48 + "/9,b47=" + b47 + ",surf0=" + surf0 + ",caves=0";
    }

    private static String verifyRecipeFilter(MinecraftServer srv) {
        int bannedFound = 0;
        for (RecipeHolder<?> rh : srv.getRecipeManager().getRecipes()) {
            String rid = rh.id().toString();
            if (rid.contains("a_10a") || rid.contains("ac_130h")) {
                bannedFound++;
            }
            var res = rh.value().getResultItem(srv.registryAccess());
            if (!res.isEmpty()) {
                var key = BuiltInRegistries.ITEM.getKey(res.getItem());
                if (key != null) {
                    String ns = key.getNamespace();
                    String full = key.toString();
                    if (ns.equals("create") || ns.equals("createbigcannons")
                            || ns.equals("ritchiesprojectilelib") || ns.equals("bridge_maker")
                            || ns.equals("ae2") || ns.equals("easy_npc")
                            || full.equals("superbwarfare:a_10a")
                            || full.equals("framedblocks:framed_wrench")) {
                        bannedFound++;
                    }
                }
            }
        }
        if (bannedFound > 0) {
            throw new AssertionError("Banned recipes still present in RecipeManager: " + bannedFound);
        }

        // Verify RightClickBlock & EntityInteract block banned non-block items (jets / framed_wrench)
        ServerLevel ow = srv.overworld();
        FakePlayer tester = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeRecipeGuard".getBytes(StandardCharsets.UTF_8)), "ProbeRecipeGuard"));
        for (String bannedId : List.of("superbwarfare:a_10a", "framedblocks:framed_wrench")) {
            Item item = BuiltInRegistries.ITEM.get(ResourceLocation.parse(bannedId));
            if (item != Items.AIR) {
                tester.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(item));
                var rcb = new PlayerInteractEvent.RightClickBlock(
                        tester, InteractionHand.MAIN_HAND, BlockPos.ZERO,
                        new BlockHitResult(Vec3.ZERO, Direction.UP, BlockPos.ZERO, false));
                NeoForge.EVENT_BUS.post(rcb);
                if (!rcb.isCanceled()) {
                    throw new AssertionError("RightClickBlock did NOT cancel banned item: " + bannedId);
                }
                Villager dummy = EntityType.VILLAGER.create(ow);
                if (dummy != null) {
                    var eis = new PlayerInteractEvent.EntityInteractSpecific(tester, InteractionHand.MAIN_HAND, dummy, Vec3.ZERO);
                    NeoForge.EVENT_BUS.post(eis);
                    var ei = new PlayerInteractEvent.EntityInteract(tester, InteractionHand.MAIN_HAND, dummy);
                    NeoForge.EVENT_BUS.post(ei);
                    dummy.discard();
                    if (!eis.isCanceled() || !ei.isCanceled()) {
                        throw new AssertionError("EntityInteract(Specific) did NOT cancel banned item: " + bannedId);
                    }
                }
            }
        }
        tester.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        return "totalKept=" + srv.getRecipeManager().getRecipes().size() + ",removed=" + RecipeFilterService.getLastRemovedCount() + ",rightClickBlockGuard=ok";
    }

    private static String verifySpawnSuppression(ServerLevel ow) {
        Cow cowNatEntity = EntityType.COW.create(ow);
        Cow cowEggEntity = EntityType.COW.create(ow);
        Villager villager = EntityType.VILLAGER.create(ow);
        Zombie zombie = EntityType.ZOMBIE.create(ow);
        if (cowNatEntity == null || cowEggEntity == null || villager == null || zombie == null) {
            throw new AssertionError("Failed to instantiate test entities");
        }
        cowNatEntity.setPos(8, 70, 8);
        cowEggEntity.setPos(8, 70, 8);
        villager.setPos(8, 70, 8);
        zombie.setPos(8, 70, 8);

        FinalizeSpawnEvent cowNat = new FinalizeSpawnEvent(cowNatEntity, ow, 8, 70, 8, ow.getCurrentDifficultyAt(new BlockPos(8, 70, 8)), MobSpawnType.NATURAL, null, null);
        NeoForge.EVENT_BUS.post(cowNat);
        if (!cowNat.isSpawnCancelled()) {
            throw new AssertionError("Natural Cow spawn was NOT suppressed!");
        }

        FinalizeSpawnEvent cowEgg = new FinalizeSpawnEvent(cowEggEntity, ow, 8, 70, 8, ow.getCurrentDifficultyAt(new BlockPos(8, 70, 8)), MobSpawnType.SPAWN_EGG, null, null);
        NeoForge.EVENT_BUS.post(cowEgg);
        if (cowEgg.isSpawnCancelled()) {
            throw new AssertionError("Spawn-egg Cow spawn should be allowed!");
        }

        FinalizeSpawnEvent vilNat = new FinalizeSpawnEvent(villager, ow, 8, 70, 8, ow.getCurrentDifficultyAt(new BlockPos(8, 70, 8)), MobSpawnType.NATURAL, null, null);
        NeoForge.EVENT_BUS.post(vilNat);
        if (vilNat.isSpawnCancelled()) {
            throw new AssertionError("Natural Villager spawn should be exempt!");
        }
        cowNatEntity.discard();
        cowEggEntity.discard();
        villager.discard();
        zombie.discard();
        return "cowNatural=blocked,cowEgg=allowed,villager=allowed";
    }

    private static String verifySiteCorePauseRollback(MinecraftServer srv, ServerLevel ow) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        SiteAnchor hq = data.getHqAnchor();
        if (!ow.getBlockState(new BlockPos(hq.x(), hq.y(), hq.z())).is(StarfallRegistry.BASTION_CORE.get())) {
            throw new AssertionError("bastion_core block not placed at HQ");
        }
        double dist = SitePlanner.horizontalDistance(hq.x(), hq.z(), data.getCitadelAnchor());
        int cMin = StarfallConfig.get().core().citadelMinDistance();
        int cMax = StarfallConfig.get().core().citadelMaxDistance();
        if (dist < cMin || dist > cMax) {
            throw new AssertionError("Citadel distance out of bounds [" + cMin + ".." + cMax + "]: " + dist);
        }
        // Ensure initial HQ build finishes cleanly before Phase 0 Day 1 start check
        BuildingEngineManager.materialize(srv, "hq");
        // Test BastionCoreBlock right-click starts campaign (READY -> ACTIVE)
        BlockPos corePos = new BlockPos(hq.x(), hq.y(), hq.z());
        FakePlayer coreUser = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeCoreUser".getBytes(StandardCharsets.UTF_8)), "ProbeCoreUser"));
        ow.getBlockState(corePos).useWithoutItem(ow, coreUser, new BlockHitResult(Vec3.atCenterOf(corePos), Direction.UP, corePos, false));
        if (data.getPhase() != CampaignPhase.ACTIVE || data.getDayNumber() != 1 || data.getDawnSnapshots().size() != 1) {
            throw new AssertionError("BastionCoreBlock click did not start Day 1 campaign!");
        }

        // Negative pause check: night time
        ow.setDayTime(15000L);
        if (CoreCampaignManager.pauseCampaign(srv).ok()) {
            throw new AssertionError("Pause should be denied at night!");
        }

        // Negative pause check: daytime with Enemy non-Monster (Phantom) near core
        ow.setDayTime(2000L);
        Phantom phantomThreat = EntityType.PHANTOM.create(ow);
        if (phantomThreat == null) throw new AssertionError("Phantom create failed");
        phantomThreat.setPos(hq.x() + 6.0, hq.y() + 4.0, hq.z() + 6.0);
        ow.addFreshEntity(phantomThreat);
        if (CoreCampaignManager.pauseCampaign(srv).ok()) {
            throw new AssertionError("Pause should be denied when Phantom (Enemy) is near Core!");
        }
        phantomThreat.discard();

        // Clear any stray chunk-generated/wildlife hostile mob within pauseCombatRadius before daytime non-combat pause check
        double clearRad = StarfallConfig.get().core().pauseCombatRadius() + 4.0;
        double clearRadSq = clearRad * clearRad;
        List<net.minecraft.world.entity.Entity> strayHostiles = new ArrayList<>();
        for (net.minecraft.world.entity.Entity ent : ow.getAllEntities()) {
            if (CoreCampaignManager.isHostileEntity(ent) && ent.isAlive() && !ent.isRemoved()) {
                double dx = ent.getX() - (hq.x() + 0.5);
                double dz = ent.getZ() - (hq.z() + 0.5);
                if (dx * dx + dz * dz <= clearRadSq) {
                    strayHostiles.add(ent);
                }
            }
        }
        for (net.minecraft.world.entity.Entity ent : strayHostiles) {
            ent.discard();
        }

        // Valid daytime non-combat pause & resume via BastionCoreBlock click
        ow.getBlockState(corePos).useWithoutItem(ow, coreUser, new BlockHitResult(Vec3.atCenterOf(corePos), Direction.UP, corePos, false));
        if (data.getPhase() != CampaignPhase.PAUSED) {
            var diagRes = CoreCampaignManager.pauseCampaign(srv);
            throw new AssertionError("BastionCoreBlock click did not pause daytime non-combat campaign (phase="
                    + data.getPhase() + ", dayTime=" + ow.getDayTime() + ", block=" + ow.getBlockState(corePos)
                    + ", msg=" + diagRes.message() + ")");
        }
        // While paused, natural Phantom spawn (Enemy, non-Monster) must be suppressed
        Phantom pausedPhantom = EntityType.PHANTOM.create(ow);
        FinalizeSpawnEvent pausedEvt = new FinalizeSpawnEvent(pausedPhantom, ow, hq.x(), hq.y(), hq.z(), ow.getCurrentDifficultyAt(BlockPos.ZERO), MobSpawnType.NATURAL, null, null);
        NeoForge.EVENT_BUS.post(pausedEvt);
        if (pausedPhantom != null) pausedPhantom.discard();
        if (!pausedEvt.isSpawnCancelled()) {
            throw new AssertionError("Natural Phantom (Enemy) spawn was NOT suppressed while paused!");
        }
        ow.getBlockState(corePos).useWithoutItem(ow, coreUser, new BlockHitResult(Vec3.atCenterOf(corePos), Direction.UP, corePos, false));
        if (data.getPhase() != CampaignPhase.ACTIVE) {
            throw new AssertionError("BastionCoreBlock click did not resume campaign");
        }

        // Advance days 2, 3, 4 -> verify 3-day ring buffer cap & multi-day offline PendingRollback preservation across repeated core_zero
        UUID p1 = UUID.nameUUIDFromBytes("ProbeP1".getBytes(StandardCharsets.UTF_8));
        UUID pOff = UUID.nameUUIDFromBytes("ProbeOfflineP2".getBytes(StandardCharsets.UTF_8));
        UUID pOffDay2 = UUID.nameUUIDFromBytes("ProbeOfflineDay2".getBytes(StandardCharsets.UTF_8));
        data.getLedger().ensurePlayerInitialized(p1, 100L);
        data.getLedger().ensurePlayerInitialized(pOff, 200L);
        ow.setDayTime(24000L);
        CoreCampaignManager.onServerTickPost(new net.neoforged.neoforge.event.tick.ServerTickEvent.Post(() -> true, srv));
        ow.setDayTime(48000L);
        CoreCampaignManager.onServerTickPost(new net.neoforged.neoforge.event.tick.ServerTickEvent.Post(() -> true, srv));
        data.getLedger().grantCredits(p1, 50L);
        data.getLedger().grantTechCores(3L);
        ow.setDayTime(72000L); // Day 4 dawn snapshot captures p1=150 credits, techCores=3
        CoreCampaignManager.onServerTickPost(new net.neoforged.neoforge.event.tick.ServerTickEvent.Post(() -> true, srv));
        if (data.getDayNumber() != 4 || data.getDawnSnapshots().size() != 3) {
            throw new AssertionError("Expected Day 4 & 3 snapshots, got day=" + data.getDayNumber() + " snaps=" + data.getDawnSnapshots().size());
        }

        // Verify player inventory/XP/health snapshot round-trip + Day 4 crate invalidation + prior Day 2 PendingRollback preservation
        FakePlayer snapPlayer = FakePlayerFactory.get(ow, new GameProfile(p1, "ProbeP1"));
        snapPlayer.getInventory().clearContent();
        snapPlayer.getInventory().setItem(0, new ItemStack(Items.EMERALD, 9));
        snapPlayer.experienceLevel = 5;
        byte[] p1SnapBytes = CoreCampaignManager.encodePlayerSnapshot(snapPlayer);
        if (p1SnapBytes == null || p1SnapBytes.length == 0) {
            throw new AssertionError("encodePlayerSnapshot returned empty bytes");
        }
        data.getDawnSnapshots().push(data.getDawnSnapshots().latest().withPlayerSnapshot(p1, 150L, p1SnapBytes));
        data.putPendingRollback(pOff, new CampaignSavedData.PendingRollback(4, 200L, p1SnapBytes));
        data.putPendingRollback(pOffDay2, new CampaignSavedData.PendingRollback(2, 333L, p1SnapBytes));

        // Simulate giveup creating a Day 4 crate before core_zero
        snapPlayer.getInventory().setItem(0, new ItemStack(Items.EMERALD, 9));
        snapPlayer.setPos(hq.x() + 3.0, hq.y() + 1.0, hq.z());
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(snapPlayer, ow.damageSources().generic()));
        if (!DownedAndRelicManager.giveUp(snapPlayer) || data.getRelicCrates().isEmpty()) {
            throw new AssertionError("Pre-rollback giveup did not spawn crate");
        }
        CampaignSavedData.RelicCrateRecord day4Crate = data.getRelicCrates().values().iterator().next();
        BlockPos day4CratePos = new BlockPos(day4Crate.x(), day4Crate.y(), day4Crate.z());

        // Mutate state mid-day 4, spawn a Phantom (non-Monster Enemy), then trigger core_zero
        ow.setDayTime(78000L);
        data.getLedger().spendCredits(p1, 120L);
        data.getLedger().spendTechCores(2L);
        Phantom waveMob = EntityType.PHANTOM.create(ow);
        if (waveMob != null) {
            waveMob.setPos(hq.x() + 12.0, hq.y() + 3.0, hq.z());
            ow.addFreshEntity(waveMob);
        }
        var dmgRes = CoreCampaignManager.damageCore(srv, 5000);
        if (!dmgRes.ok() || data.getPhase() != CampaignPhase.ACTIVE || data.getDayNumber() != 4
                || ow.getDayTime() != 72000L || data.getCoreHp() != data.getCoreMaxHp()
                || data.getLedger().getCredits(p1) != 150L || data.getLedger().getTeamTechCores() != 3L
                || (waveMob != null && waveMob.isAlive())) {
            throw new AssertionError("core_zero rollback failed to restore exact Day 4 dawn state!");
        }
        if (!data.getRelicCrates().isEmpty() || !ow.getBlockState(day4CratePos).isAir()) {
            throw new AssertionError("core_zero rollback failed to remove Day 4 Foxhole Relic Crate (duplication risk)!");
        }
        if (data.snapshotPendingRollbacks().get(pOffDay2) == null) {
            throw new AssertionError("Repeated core_zero erased unconsumed earlier-day PendingRollback!");
        }
        CoreCampaignManager.restoreSinglePlayerFromBytes(srv, data, snapPlayer, data.getDawnSnapshots().latest().copyPlayerNbt(p1));
        if (!snapPlayer.getInventory().getItem(0).is(Items.EMERALD) || snapPlayer.getInventory().getItem(0).getCount() != 9 || snapPlayer.experienceLevel != 5) {
            throw new AssertionError("restoreSinglePlayerFromBytes failed to restore inventory/XP");
        }
        data.putPendingRollback(pOff, new CampaignSavedData.PendingRollback(4, 200L, p1SnapBytes));
        return "day=4,snaps=3,rollback=verified,antiDupe=ok,multiDayPending=ok,citadelDist=" + Math.round(dist);
    }

    private static String verifyDownedAndRelicFlow(MinecraftServer srv, ServerLevel ow) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        SiteAnchor hq = data.getHqAnchor();
        FakePlayer wounded = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeWounded".getBytes(StandardCharsets.UTF_8)), "ProbeWounded"));
        FakePlayer rescuer = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeRescuer".getBytes(StandardCharsets.UTF_8)), "ProbeRescuer"));
        wounded.setPos(hq.x() + 4.0, hq.y() + 1.0, hq.z());
        rescuer.setPos(hq.x() + 5.0, hq.y() + 1.0, hq.z());

        // 1. Trigger lethal LivingDeathEvent while riding a Pig -> dismounts & enters downed 75s + blocks interaction
        Pig mount = EntityType.PIG.create(ow);
        if (mount != null) {
            mount.setPos(hq.x() + 4.0, hq.y() + 1.0, hq.z());
            ow.addFreshEntity(mount);
            wounded.startRiding(mount, true);
        }
        LivingDeathEvent deathEvt = new LivingDeathEvent(wounded, ow.damageSources().mobAttack(wounded));
        NeoForge.EVENT_BUS.post(deathEvt);
        if (mount != null) mount.discard();
        if (!deathEvt.isCanceled() || !data.getDownedLogic().isDowned(wounded.getUUID()) || wounded.isPassenger()) {
            throw new AssertionError("LivingDeathEvent did not dismount & enter downed state");
        }
        var coreBlockClick = new PlayerInteractEvent.RightClickBlock(
                wounded, InteractionHand.MAIN_HAND, new BlockPos(hq.x(), hq.y(), hq.z()),
                new BlockHitResult(Vec3.ZERO, Direction.UP, new BlockPos(hq.x(), hq.y(), hq.z()), false));
        NeoForge.EVENT_BUS.post(coreBlockClick);
        if (!coreBlockClick.isCanceled()) {
            throw new AssertionError("Downed player RightClickBlock was NOT canceled!");
        }
        Villager testVillager = EntityType.VILLAGER.create(ow);
        if (testVillager != null) {
            var entClick = new PlayerInteractEvent.EntityInteract(wounded, InteractionHand.MAIN_HAND, testVillager);
            NeoForge.EVENT_BUS.post(entClick);
            testVillager.discard();
            if (!entClick.isCanceled()) {
                throw new AssertionError("Downed player EntityInteract on non-player was NOT canceled!");
            }
        }

        // Verify downed damage guard blocks normal damage yet allows BYPASSES_INVULNERABILITY (/kill) through
        LivingDamageEvent.Pre downedMobDmg = new LivingDamageEvent.Pre(wounded, new DamageContainer(ow.damageSources().mobAttack(wounded), 10.0f));
        NeoForge.EVENT_BUS.post(downedMobDmg);
        LivingDamageEvent.Pre downedKillDmg = new LivingDamageEvent.Pre(wounded, new DamageContainer(ow.damageSources().genericKill(), 100.0f));
        NeoForge.EVENT_BUS.post(downedKillDmg);
        if (downedMobDmg.getNewDamage() != 0.0f || downedKillDmg.getNewDamage() <= 0.0f) {
            throw new AssertionError("Downed damage guard blocked genericKill or failed mob block");
        }

        // Simulate real client dual-packet + fallthrough RightClickItem while rescuer holds an item in MAIN_HAND
        rescuer.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.DIAMOND_SWORD));
        rescuer.setShiftKeyDown(true);
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteractSpecific(rescuer, InteractionHand.MAIN_HAND, wounded, Vec3.ZERO));
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(rescuer, InteractionHand.MAIN_HAND, wounded));
        var fallthroughRci = new PlayerInteractEvent.RightClickItem(rescuer, InteractionHand.MAIN_HAND);
        NeoForge.EVENT_BUS.post(fallthroughRci);
        if (!data.getDownedLogic().isBeingCarried(wounded.getUUID()) || !fallthroughRci.isCanceled()) {
            throw new AssertionError("Shift+RightClick carry with held item was dropped on same-tick RightClickItem!");
        }
        rescuer.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        if (!DownedAndRelicManager.dropCarriedTeammate(rescuer) || data.getDownedLogic().isBeingCarried(wounded.getUUID())) {
            throw new AssertionError("dropCarriedTeammate failed");
        }
        rescuer.setShiftKeyDown(false);

        // 3. Teammate 0-cost revive 0 -> 100%: verify dual-event per click advances by EXACTLY 1 step (not 2!)
        int steps = StarfallConfig.get().core().reviveDurationSeconds();
        for (int i = 0; i < steps - 1; i++) {
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteractSpecific(rescuer, InteractionHand.MAIN_HAND, wounded, Vec3.ZERO));
            NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(rescuer, InteractionHand.MAIN_HAND, wounded));
        }
        if (!data.getDownedLogic().isDowned(wounded.getUUID())) {
            throw new AssertionError("Teammate revive double-ticked and finished early before " + steps + " clicks!");
        }
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteractSpecific(rescuer, InteractionHand.MAIN_HAND, wounded, Vec3.ZERO));
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(rescuer, InteractionHand.MAIN_HAND, wounded));
        if (data.getDownedLogic().isDowned(wounded.getUUID())) {
            throw new AssertionError("Teammate revive failed to bring player up at " + steps + " clicks");
        }

        // 4. Solo self-revive injector works in OFF_HAND aiming at block + MAIN_HAND aiming at entity + cooldown rejection + /kill cleanup
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wounded, ow.damageSources().generic()));
        if (!data.getDownedLogic().isDowned(wounded.getUUID())) {
            throw new AssertionError("Failed re-entering downed for injector test");
        }
        ItemStack inj = new ItemStack(StarfallRegistry.SELF_REVIVE_INJECTOR.get(), 2);
        wounded.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        wounded.setItemInHand(InteractionHand.OFF_HAND, inj);
        var injOffhandBlock = new PlayerInteractEvent.RightClickBlock(
                wounded, InteractionHand.OFF_HAND, new BlockPos(hq.x(), hq.y(), hq.z()),
                new BlockHitResult(Vec3.ZERO, Direction.UP, new BlockPos(hq.x(), hq.y(), hq.z()), false));
        NeoForge.EVENT_BUS.post(injOffhandBlock);
        if (!injOffhandBlock.isCanceled() || data.getDownedLogic().isDowned(wounded.getUUID()) || inj.getCount() != 1) {
            throw new AssertionError("Offhand self-revive injector aiming at block failed!");
        }
        wounded.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY);
        wounded.setItemInHand(InteractionHand.MAIN_HAND, inj);
        // Reset cooldown to past tick (1L) cleanly and test EntityInteract + trailing RightClickItem suppression
        data.getDownedLogic().setSelfReviveCooldownUntil(wounded.getUUID(), 1L);
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wounded, ow.damageSources().generic()));
        NeoForge.EVENT_BUS.post(new PlayerInteractEvent.EntityInteract(wounded, InteractionHand.MAIN_HAND, rescuer));
        var injTrailingRci = new PlayerInteractEvent.RightClickItem(wounded, InteractionHand.MAIN_HAND);
        NeoForge.EVENT_BUS.post(injTrailingRci);
        if (data.getDownedLogic().isDowned(wounded.getUUID()) || !DownedAndRelicManager.didJustSelfReviveThisTick(wounded) || !injTrailingRci.isCanceled()) {
            throw new AssertionError("Entity-aimed self-revive injector or trailing RightClickItem suppression failed!");
        }
        wounded.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(StarfallRegistry.SELF_REVIVE_INJECTOR.get(), 1));
        ItemStack injAfter = wounded.getMainHandItem();
        // Re-down immediately -> injector must be rejected on cooldown without consuming item
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wounded, ow.damageSources().generic()));
        if (DownedAndRelicManager.tryUseSelfReviveInjector(wounded, injAfter) || injAfter.getCount() != 1) {
            throw new AssertionError("Self-revive cooldown check failed");
        }
        // Verify BYPASSES_INVULNERABILITY (/kill) clears downed state cleanly
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wounded, ow.damageSources().genericKill()));
        if (data.getDownedLogic().isDowned(wounded.getUUID())) {
            throw new AssertionError("genericKill failed to clear downed state!");
        }
        // Verify multiplayer party wipe: empty wipeP1 spawns 0 crates, item-holding wipeP2 spawns 1 crate
        FakePlayer wipeP1 = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeWipe1".getBytes(StandardCharsets.UTF_8)), "ProbeWipe1"));
        FakePlayer wipeP2 = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeWipe2".getBytes(StandardCharsets.UTF_8)), "ProbeWipe2"));
        wipeP1.setPos(hq.x() + 8.0, hq.y() + 1.0, hq.z());
        wipeP2.setPos(hq.x() + 10.0, hq.y() + 1.0, hq.z());
        wipeP1.getInventory().clearContent();
        wipeP2.getInventory().clearContent();
        wipeP2.getInventory().setItem(0, new ItemStack(Items.IRON_INGOT, 3));
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wipeP1, ow.damageSources().generic()));
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wipeP2, ow.damageSources().generic()));
        boolean wiped = false;
        for (int t = 0; t < 65; t++) {
            if (DownedAndRelicManager.evaluatePartyWipeRoster(srv, ow, data.getDownedLogic(), List.of(wipeP1, wipeP2))) {
                wiped = true;
                break;
            }
        }
        if (!wiped || data.getDownedLogic().isDowned(wipeP1.getUUID()) || data.getDownedLogic().isDowned(wipeP2.getUUID())
                || data.getRelicCrates().size() != 1) {
            throw new AssertionError("Multiplayer party wipe did not resolve cleanly (crates=" + data.getRelicCrates().size() + ")");
        }
        // Clean up wipeP2's crate so Part 2 only tests wounded's item crate
        for (var r : new ArrayList<>(data.getRelicCrates().values())) {
            BlockPos rp = new BlockPos(r.x(), r.y(), r.z());
            ow.setBlock(rp, Blocks.AIR.defaultBlockState(), 3);
            data.removeRelicCrate(r.crateId());
        }

        // Re-down for final giveUp test -> leaves crate with 2 item stacks for Part 2 partial/full drain & cold restart
        NeoForge.EVENT_BUS.post(new LivingDeathEvent(wounded, ow.damageSources().generic()));

        // 5. Give up -> creates Foxhole Relic Crate with player's inventory & ZERO day rollback!
        wounded.getInventory().clearContent();
        wounded.getInventory().setItem(0, new ItemStack(Items.DIAMOND, 7));
        wounded.getInventory().setItem(1, new ItemStack(StarfallRegistry.REFINED_ALLOY_INGOT.get(), 12));
        int dayBeforeGiveup = data.getDayNumber();
        if (!DownedAndRelicManager.giveUp(wounded)) {
            throw new AssertionError("giveUp failed");
        }
        if (data.getDayNumber() != dayBeforeGiveup) {
            throw new AssertionError("giveUp must NOT roll back dayNumber!");
        }
        if (data.getRelicCrates().isEmpty()) {
            throw new AssertionError("No Foxhole Relic Crate registered after giveUp");
        }
        CampaignSavedData.RelicCrateRecord rec = data.getRelicCrates().values().iterator().next();
        BlockPos cratePos = new BlockPos(rec.x(), rec.y(), rec.z());
        if (!ow.getBlockState(cratePos).is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
            throw new AssertionError("Foxhole Relic Crate block missing at " + cratePos);
        }
        BlockEntity be = ow.getBlockEntity(cratePos);
        if (!(be instanceof StarfallRegistry.FoxholeRelicCrateBlockEntity crateBe) || crateBe.countNonEmptySlots() < 2) {
            throw new AssertionError("Foxhole Relic Crate inventory empty");
        }
        return "revive=ok,carry=ok,injector=ok,cratePos=" + cratePos.toShortString() + ",dayKept=" + dayBeforeGiveup;
    }

    private static String verifyLootAndHotReload(MinecraftServer srv, ServerLevel ow) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        UUID killerId = UUID.nameUUIDFromBytes("ProbeLootKiller".getBytes(StandardCharsets.UTF_8));
        FakePlayer killer = FakePlayerFactory.get(ow, new GameProfile(killerId, "ProbeLootKiller"));
        long beforeCredits = data.getLedger().getCredits(killerId);
        long beforeTech = data.getLedger().getTeamTechCores();

        Zombie mob = EntityType.ZOMBIE.create(ow);
        if (mob == null) throw new AssertionError("Failed creating Zombie for loot check");
        mob.addTag("starfall_boss");
        List<ItemEntity> drops = new ArrayList<>();
        drops.add(new ItemEntity(ow, 0, 70, 0, new ItemStack(Items.ROTTEN_FLESH)));
        drops.add(new ItemEntity(ow, 0, 70, 0, new ItemStack(Items.IRON_SWORD)));
        drops.add(new ItemEntity(ow, 0, 70, 0, new ItemStack(Items.DIAMOND)));
        NeoForge.EVENT_BUS.post(new LivingDropsEvent(mob, ow.damageSources().playerAttack(killer), drops, false));
        mob.discard();
        if (drops.size() != 1 || !drops.get(0).getItem().is(Items.DIAMOND)) {
            throw new AssertionError("LootFilterHandler failed clearing junk drops cleanly: remaining=" + drops.size());
        }
        long afterCredits = data.getLedger().getCredits(killerId);
        long afterTech = data.getLedger().getTeamTechCores();
        if (afterCredits <= beforeCredits || afterTech != beforeTech + StarfallConfig.get().loot().bossTechCoreDrop()) {
            throw new AssertionError("LootFilterHandler credit/boss TechCore reward mismatch: credDelta="
                    + (afterCredits - beforeCredits) + " techDelta=" + (afterTech - beforeTech));
        }
        // Test real /starfall reload command execution
        srv.getCommands().performPrefixedCommand(srv.createCommandSourceStack(), "starfall reload");
        String cfgStr = verifyConfigHotReload(srv);
        return "junkCleared=ok,bossTech=" + (afterTech - beforeTech) + ",cmdReload=ok," + cfgStr;
    }

    private static String verifyConfigHotReload(MinecraftServer srv) {
        Path cfgDir = FMLPaths.CONFIGDIR.get().resolve("starfall");
        Path corePath = cfgDir.resolve("core.json");
        try {
            String orig = Files.readString(corePath, StandardCharsets.UTF_8);
            // Valid hot-reload
            String modified = orig.replace("\"startingCredits\": 120", "\"startingCredits\": 250");
            Files.writeString(corePath, modified, StandardCharsets.UTF_8);
            var okRes = StarfallConfig.reload(cfgDir);
            if (!okRes.ok() || StarfallConfig.get().core().startingCredits() != 250L) {
                throw new AssertionError("Hot-reload valid update failed");
            }
            // Malformed JSON must fail cleanly and keep startingCredits=250
            Files.writeString(corePath, "{ broken json !!!", StandardCharsets.UTF_8);
            var badRes = StarfallConfig.reload(cfgDir);
            if (badRes.ok() || StarfallConfig.get().core().startingCredits() != 250L) {
                throw new AssertionError("Malformed JSON corrupted previous active config snapshot");
            }
            // Restore original
            Files.writeString(corePath, orig, StandardCharsets.UTF_8);
            StarfallConfig.reload(cfgDir);
            return "hotReload=ok,malformedGuard=ok";
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static String verifyPostRestartPersistence(MinecraftServer srv, ServerLevel ow) {
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() != CampaignPhase.ACTIVE || data.getDayNumber() != 4) {
            throw new AssertionError("Post-restart phase/day lost: phase=" + data.getPhase() + " day=" + data.getDayNumber());
        }
        if (data.getDawnSnapshots().size() != 3) {
            throw new AssertionError("Post-restart dawn snapshots lost: " + data.getDawnSnapshots().size());
        }
        SiteAnchor hq = data.getHqAnchor();
        if (hq == null || !ow.getBlockState(new BlockPos(hq.x(), hq.y(), hq.z())).is(StarfallRegistry.BASTION_CORE.get())) {
            throw new AssertionError("Post-restart bastion_core block missing at HQ");
        }
        UUID p1 = UUID.nameUUIDFromBytes("ProbeP1".getBytes(StandardCharsets.UTF_8));
        if (data.getLedger().getCredits(p1) != 150L || data.getLedger().getTeamTechCores() < 3L) {
            throw new AssertionError("Post-restart ledger mismatch: credits=" + data.getLedger().getCredits(p1)
                    + " techCores=" + data.getLedger().getTeamTechCores());
        }
        UUID pOff = UUID.nameUUIDFromBytes("ProbeOfflineP2".getBytes(StandardCharsets.UTF_8));
        CampaignSavedData.PendingRollback pendingOff = data.consumePendingRollback(pOff);
        if (pendingOff == null || pendingOff.dayNumber() != 4 || pendingOff.credits() != 200L || pendingOff.nbtBytes().length == 0) {
            throw new AssertionError("Post-restart PendingRollback for offline player lost or corrupted");
        }
        UUID pOffDay2 = UUID.nameUUIDFromBytes("ProbeOfflineDay2".getBytes(StandardCharsets.UTF_8));
        CampaignSavedData.PendingRollback pendingDay2 = data.consumePendingRollback(pOffDay2);
        if (pendingDay2 == null || pendingDay2.dayNumber() != 2 || pendingDay2.credits() != 333L) {
            throw new AssertionError("Post-restart Day 2 PendingRollback lost across repeated core_zero!");
        }
        FakePlayer pOffPlayer = FakePlayerFactory.get(ow, new GameProfile(pOff, "ProbeOfflineP2"));
        pOffPlayer.getInventory().clearContent();
        CoreCampaignManager.restoreSinglePlayerFromBytes(srv, data, pOffPlayer, pendingOff.nbtBytes());
        if (!pOffPlayer.getInventory().getItem(0).is(Items.EMERALD) || pOffPlayer.getInventory().getItem(0).getCount() != 9) {
            throw new AssertionError("Post-restart offline player inventory restoration failed");
        }
        if (data.getRelicCrates().isEmpty()) {
            throw new AssertionError("Post-restart relic crate record lost");
        }
        CampaignSavedData.RelicCrateRecord rec = data.getRelicCrates().values().iterator().next();
        BlockPos cratePos = new BlockPos(rec.x(), rec.y(), rec.z());
        if (!ow.getBlockState(cratePos).is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get())) {
            throw new AssertionError("Relic crate block missing after cold restart at " + cratePos);
        }

        // Test partial crate drain when collector inventory is nearly full (leaves 1 slot in crate, crate stays!)
        FakePlayer collector = FakePlayerFactory.get(ow, new GameProfile(UUID.nameUUIDFromBytes("ProbeCollector".getBytes(StandardCharsets.UTF_8)), "ProbeCollector"));
        collector.getInventory().clearContent();
        for (int i = 0; i < collector.getInventory().items.size(); i++) {
            collector.getInventory().items.set(i, new ItemStack(Items.STICK, 64));
        }
        collector.getInventory().items.set(0, ItemStack.EMPTY); // Leave exactly 1 main slot open
        ow.getBlockState(cratePos).useWithoutItem(ow, collector, new BlockHitResult(Vec3.atCenterOf(cratePos), Direction.UP, cratePos, false));
        if (!ow.getBlockState(cratePos).is(StarfallRegistry.FOXHOLE_RELIC_CRATE.get()) || data.getRelicCrates().isEmpty()) {
            throw new AssertionError("Partial crate drain prematurely removed crate!");
        }

        // Now clear collector inventory & drain remaining item -> verify auto-removal!
        int firstSlotDiamonds = collector.getInventory().items.get(0).is(Items.DIAMOND) ? collector.getInventory().items.get(0).getCount() : 0;
        int firstSlotAlloy = collector.getInventory().items.get(0).is(StarfallRegistry.REFINED_ALLOY_INGOT.get()) ? collector.getInventory().items.get(0).getCount() : 0;
        collector.getInventory().clearContent();
        ow.getBlockState(cratePos).useWithoutItem(ow, collector, new BlockHitResult(Vec3.atCenterOf(cratePos), Direction.UP, cratePos, false));
        int diamonds = firstSlotDiamonds;
        int alloy = firstSlotAlloy;
        for (int i = 0; i < collector.getInventory().getContainerSize(); i++) {
            ItemStack st = collector.getInventory().getItem(i);
            if (st.is(Items.DIAMOND)) diamonds += st.getCount();
            if (st.is(StarfallRegistry.REFINED_ALLOY_INGOT.get())) alloy += st.getCount();
        }
        if (diamonds != 7 || alloy != 12) {
            throw new AssertionError("Drained crate items mismatch: diamonds=" + diamonds + " alloy=" + alloy);
        }
        if (!ow.getBlockState(cratePos).isAir() || !data.getRelicCrates().isEmpty()) {
            throw new AssertionError("Crate block or record was NOT auto-removed after draining");
        }
        return "persistedDay=4,snaps=3,partialDrain=ok,drainedDiamonds=7,drainedAlloy=12,crateRemoved=true";
    }

    private static int cmdLogisticsStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        OutpostLogisticsLogic.syncFromRegistry(store, data.getStructureRegistry(), BlueprintManifest.get(), cfg);
        LogisticsStore.HqLogisticsState hq = store.getHq();
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[星殞後勤] §f精煉合金池:%d 錠 | 維護補給箱庫存:%d | 精煉佇列:%d | 已啟用車隊:%d",
                hq.refinedAlloyPool, hq.upkeepCrateStock, hq.refineryQueue.size(), store.allConvoys().size()
        )), false);
        src.sendSuccess(() -> Component.literal(String.format(
                "  §7[HQ碼頭] 卸貨/維護貨台:§f(%d, %d, %d) §7| 停車位:§f(%.0f, %.0f, %.0f)",
                hq.dockPadX, hq.dockPadY, hq.dockPadZ, hq.dockBayX, hq.dockBayY, hq.dockBayZ
        )), false);
        int padCap = cfg.outpostPadMaxCrates();
        double prodInterval = cfg.outpostProductionIntervalSeconds();
        for (LogisticsStore.OutpostLogisticsState op : store.allOutposts()) {
            double nextSec = op.padOreCrateTiers.size() >= padCap
                    ? 0.0
                    : Math.max(0.0, prodInterval - op.productionProgressSeconds);
            String nextStr = op.isStarved()
                    ? "暫停"
                    : (op.padOreCrateTiers.size() >= padCap ? "已滿" : String.format("%.0fs", nextSec));
            src.sendSuccess(() -> Component.literal(String.format(
                    "  §7- §e%s §f(T%d) | 維護:%.0f/%.0fs%s | 原礦:%d/%d 箱 (下一箱:%s) | 貨台:(%d,%d,%d) | 路邊車位:(%.0f,%.0f,%.0f)",
                    op.outpostId, op.tier, op.upkeepSecondsRemaining, (double) cfg.outpostUpkeepMaxSeconds(),
                    op.isStarved() ? " §c[斷補停產]" : "", op.padOreCrateTiers.size(), padCap, nextStr,
                    op.padX, op.padY, op.padZ, op.bayX, op.bayY, op.bayZ
            )), false);
        }
        return 1;
    }

    private static int cmdLogisticsClaim(CommandSourceStack src, String kind, int count) {
        if (!(src.getEntity() instanceof ServerPlayer sp)) {
            src.sendFailure(Component.literal("請由玩家執行領取指令。"));
            return 0;
        }
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == com.starfall.bastion.state.CampaignPhase.STAGING) {
            src.sendFailure(Component.literal("§c戰備待機階段禁止領取精煉物資。"));
            return 0;
        }
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§c黎明結構還原進行中，暫停物資領取。"));
            return 0;
        }
        if (!isPlayerAtHqLogistics(data, sp)) {
            src.sendFailure(Component.literal("§c嚴禁無線跨距領取物資！請先返回主基地或 AE2 物流中心附近操作。"));
            return 0;
        }
        LogisticsStore store = data.getLogisticsStore();
        String norm = kind == null ? "ingots" : kind.trim().toLowerCase(java.util.Locale.ROOT);
        if ("crate".equals(norm)) {
            int ingotsNeeded = count * 9;
            if (store.getHq().refinedAlloyPool < ingotsNeeded) {
                src.sendFailure(Component.literal("§c精煉合金池不足（每箱精煉合金箱需 9 錠，目前池存 " + store.getHq().refinedAlloyPool + " 錠）。"));
                return 0;
            }
            OutpostLogisticsLogic.claimRefinedAlloyIngots(store, ingotsNeeded);
            for (int i = 0; i < count; i++) {
                ItemStack st = new ItemStack(StarfallRegistry.REFINED_ALLOY_CRATE.get(), 1);
                if (!sp.getInventory().add(st)) sp.drop(st, false);
            }
            data.setDirty();
            src.sendSuccess(() -> Component.literal("§a[領取完成] §f已領取 " + count + " 箱精煉合金貨箱（扣除 " + ingotsNeeded + " 錠）。"), false);
            return 1;
        }
        int claimed = OutpostLogisticsLogic.claimRefinedAlloyIngots(store, Math.max(1, count));
        if (claimed <= 0) {
            src.sendFailure(Component.literal("§cHQ 精煉合金產出池目前為空。"));
            return 0;
        }
        int rem = claimed;
        while (rem > 0) {
            int chunk = Math.min(64, rem);
            ItemStack st = new ItemStack(StarfallRegistry.REFINED_ALLOY_INGOT.get(), chunk);
            if (!sp.getInventory().add(st) && !st.isEmpty()) sp.drop(st, false);
            rem -= chunk;
        }
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§a[領取完成] §f已領取 " + claimed + " 錠精煉合金（剩餘池存 " + store.getHq().refinedAlloyPool + "）。"), false);
        return 1;
    }

    private static int cmdLogisticsTakeUpkeep(CommandSourceStack src) {
        if (!(src.getEntity() instanceof ServerPlayer sp)) {
            src.sendFailure(Component.literal("請由玩家執行搬運領取。"));
            return 0;
        }
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == com.starfall.bastion.state.CampaignPhase.STAGING) {
            src.sendFailure(Component.literal("§c戰備待機階段禁止領取維護箱。"));
            return 0;
        }
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§c黎明結構還原進行中，暫停物資領取。"));
            return 0;
        }
        if (com.starfall.bastion.core.DownedAndRelicManager.isPlayerDowned(src.getServer(), sp.getUUID())) {
            src.sendFailure(Component.literal("§c倒地狀態下無法搬運維護補給箱。"));
            return 0;
        }
        if (sp.isPassenger()) {
            src.sendFailure(Component.literal("§c乘車／乘機狀態下禁止領取維護補給箱，請先下車！"));
            return 0;
        }
        if (!isPlayerAtHqLogistics(data, sp)) {
            src.sendFailure(Component.literal("§c嚴禁無線跨距領取維護箱！請先返回主基地或 AE2 物流中心附近操作。"));
            return 0;
        }
        LogisticsStore store = data.getLogisticsStore();
        if (PhysicalCargoCarryService.isCarryingCrate(data, sp.getUUID())) {
            src.sendFailure(Component.literal("§c您目前已雙手抱箱中！"));
            return 0;
        }
        if (store.getHq().upkeepCrateStock <= 0) {
            src.sendFailure(Component.literal("§cHQ 目前無備妥的維護補給箱。"));
            return 0;
        }
        store.getHq().upkeepCrateStock--;
        LogisticsStore.CarriedCrateRecord rec = new LogisticsStore.CarriedCrateRecord(
                sp.getUUID(), FleetPolicyLogic.CRATE_UPKEEP, 1, 0, "hq", ow.getGameTime()
        );
        store.setCarriedCrate(rec);
        PhysicalCargoCarryService.syncPlayerCarryToClients(sp, rec);
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§a[維護箱領取] §f已雙手舉起 1 箱哨站維護補給箱（剩餘庫存 " + store.getHq().upkeepCrateStock + "）。"), false);
        return 1;
    }

    private static int cmdConvoyStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        var logSlot = data.getStructureRegistry().findBySlot("ae2_logistics_center");
        int logTier = logSlot != null ? logSlot.tier() : 0;
        int maxPool = StarfallConfig.get().logistics().convoyPoolCapForLogisticsTier(logTier);
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[補給車隊] §f目前車隊 %d / %d (物流中心 T%d) | tick耗時=%.3fms",
                store.allConvoys().size(), maxPool, logTier, SupplyConvoyManager.getLastTickMs()
        )), false);
        for (LogisticsStore.ConvoyMissionRecord m : store.allConvoys()) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "  §7- §e%s §f[%s|%s] 目標:%s | 貨物:%d/4 | 座標:(%.0f,%.0f,%.0f)%s",
                    m.convoyId, m.state.name(), m.virtualMode ? "虛擬巡航" : "實體具現",
                    m.targetOutpostId.isEmpty() ? "HQ待命" : m.targetOutpostId,
                    m.cargo.size(), m.x, m.y, m.z,
                    m.blockedReason.isEmpty() ? "" : (" §c(" + m.blockedReason + ")")
            )), false);
        }
        return 1;
    }

    private static int cmdConvoyExpand(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        var logSlot = data.getStructureRegistry().findBySlot("ae2_logistics_center");
        int logTier = logSlot != null ? logSlot.tier() : 0;
        int maxPool = cfg.convoyPoolCapForLogisticsTier(logTier);
        if (store.getHq().unlockedConvoys >= maxPool) {
            src.sendFailure(Component.literal("§c已達目前物流中心 T" + logTier + " 車隊上限 (" + maxPool + " 輛)。"));
            return 0;
        }
        long expandCost = Math.max(50L, cfg.upkeepCratePrepCreditsCost() * 10L);
        if (!src.hasPermission(2) && !data.getLedger().spendTeamTreasuryCredits(expandCost)) {
            src.sendFailure(Component.literal("§c團隊國庫資金不足，擴編需 " + expandCost + " 信用點！"));
            return 0;
        }
        store.getHq().unlockedConvoys++;
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§a[車隊擴編] §f車隊池上限已擴編至 " + store.getHq().unlockedConvoys + " / " + maxPool + " 輛。"), true);
        return 1;
    }

    private static int cmdConvoyDispatch(CommandSourceStack src, String outpostId) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        LogisticsConfig cfg = StarfallConfig.get().logistics();
        for (LogisticsStore.ConvoyMissionRecord m : store.allConvoys()) {
            if (m.state == LogisticsStore.ConvoyFsmState.IDLE_HQ) {
                var res = SupplyConvoyManager.startConvoyMissionToOutpost(ow, data, m, outpostId, store.getHq().upkeepCrateStock > 0, cfg);
                src.sendSuccess(() -> Component.literal((res.ok() ? "§a" : "§c") + res.message()), true);
                return res.ok() ? 1 : 0;
            }
        }
        src.sendFailure(Component.literal("§c目前無閒置車隊可派車（可使用 /starfall convoy expand 擴編）。"));
        return 0;
    }

    private static int cmdConvoyRecall(CommandSourceStack src, String convoyId) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore.ConvoyMissionRecord m = data.getLogisticsStore().getConvoy(convoyId);
        if (m == null) {
            src.sendFailure(Component.literal("§c找不到車隊：" + convoyId));
            return 0;
        }
        if (!m.virtualMode || !m.vehicleUuid.isBlank()) {
            SupplyConvoyManager.dematerializeConvoy(ow, data, m, true);
        }
        if (!m.cargo.isEmpty()) {
            // Protect & drop stranded convoy cargo safely roadside (never delete or teleport to HQ)
            for (LogisticsStore.CargoItem ci : m.cargo) {
                net.minecraft.world.entity.item.ItemEntity ie = new net.minecraft.world.entity.item.ItemEntity(
                        ow, m.x, m.y + 0.5, m.z,
                        PhysicalCargoCarryService.createCrateItemStack(ci.crateId(), ci.tier(), ci.alloyYield(), ci.sourceOutpostId())
                );
                com.starfall.bastion.logistics.VehicleHooks.protectSpawnedCrateDrop(ie);
                ow.addFreshEntity(ie);
            }
            m.cargo.clear();
        }
        data.getLogisticsStore().releaseAllBaysForConvoy(m.convoyId);
        m.state = LogisticsStore.ConvoyFsmState.IDLE_HQ;
        m.targetOutpostId = "";
        m.returnLeg = false;
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§e[車隊召回] §f" + convoyId + " 已歸隊待命（若有貨箱已原地安全保護落箱）。"), true);
        return 1;
    }

    private static boolean isPlayerAtHqLogistics(CampaignSavedData data, ServerPlayer sp) {
        if (sp.isCreative() && sp.hasPermissions(2)) return true;
        var hq = data.getLogisticsStore().getHq();
        if (Math.hypot(sp.getX() - (hq.dockX + 0.5), sp.getZ() - (hq.dockZ + 0.5)) <= 24.0
                || Math.hypot(sp.getX() - (hq.dockPadX + 0.5), sp.getZ() - (hq.dockPadZ + 0.5)) <= 24.0
                || Math.hypot(sp.getX() - hq.dockBayX, sp.getZ() - hq.dockBayZ) <= 24.0) {
            return true;
        }
        var hqs = data.getStructureRegistry().getHqState();
        return hqs != null
                && sp.getX() >= hqs.minX() - 4.0 && sp.getX() <= hqs.maxX() + 4.0
                && sp.getZ() >= hqs.minZ() - 4.0 && sp.getZ() <= hqs.maxZ() + 4.0;
    }

    private static int cmdFleetStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        LogisticsStore store = data.getLogisticsStore();
        int cap = PlayerFleetService.getTeamFleetCap(data);
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[全隊玩家車隊] §f目前登記 %d / %d 輛（隨載具機庫停機坪階級擴充，與 AI 補給車隊分開）",
                store.countFleetVehicles(), cap
        )), false);
        for (LogisticsStore.PlayerFleetVehicleRecord fv : store.allFleetVehicles()) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "  §7- §e%s §f(%s) 座標:(%.0f,%.0f,%.0f) 擁有者:%s",
                    fv.vehicleUuid.toString().substring(0, 8), fv.entityType, fv.lastX, fv.lastY, fv.lastZ,
                    fv.ownerName.isEmpty() ? "未指定" : fv.ownerName
            )), false);
        }
        return 1;
    }

    private static int cmdFleetTow(CommandSourceStack src, String target) {
        ServerLevel ow = src.getServer().overworld();
        ServerPlayer sp = src.getEntity() instanceof ServerPlayer p ? p : null;
        var res = PlayerFleetService.towVehicleByCommand(ow, sp, target);
        if (res.ok()) {
            src.sendSuccess(() -> Component.literal("§a[救援拖吊] §f" + res.message()), true);
            return 1;
        }
        src.sendFailure(Component.literal("§c[拖吊拒絕] §f" + res.message()));
        return 0;
    }

    // --- Phase 4 Commands: /starfall power & /starfall defense (pure command control, zero terminal right-click) ---

    private static int cmdPowerStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        DefenseConfig cfg = StarfallConfig.get().defense();
        DefenseStore store = data.getDefenseStore();
        DefenseStore.PowerGridState p = store.getPower();
        PowerGridLogic.syncCapacity(p, cfg);
        PowerGridLogic.LoadBreakdown lb = PowerGridLogic.computeDemand(store, cfg, DefenseManager.isRadarBuilt(data.getStructureRegistry()));
        p.demandKw = lb.totalKw();
        String stateStr = p.blackoutActive
                ? ("§c全網跳電 (" + p.blackoutReason + ", 剩餘 " + (p.blackoutRemainingTicks / 20) + "s)")
                : (p.demandKw > p.supplyKw ? "§e過載消耗備援電池" : "§a穩定供電");
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[基地電網] §f狀態:%s §7| §f反應爐:T%d%s §7| §f負載:%d / %d kW §7| §f電池:%.0f / %.0f kWs §7| §f卸載:%s",
                stateStr, p.reactorTier, p.substationOnline ? "+S6" : "",
                p.demandKw, p.supplyKw, p.batteryKwSec, p.batteryMaxKwSec,
                p.shedSystems.isEmpty() ? "無" : String.join(",", p.shedSystems)
        )), false);
        src.sendSuccess(() -> Component.literal(String.format(
                "  §7耗電明細：核心=%dkW MFFS=%dkW CBC=%dkW TaCZ=%dkW AE2=%dkW 停機坪=%dkW 雷達=%dkW (跳電次數=%d 穩壓=%ds)",
                lb.coreKw(), lb.mffsKw(), lb.cbcKw(), lb.taczKw(), lb.ae2Kw(), lb.helipadKw(), lb.radarKw(),
                p.tripCount, p.batteryStabilizeRemainingTicks / 20
        )), false);
        return 1;
    }

    private static int cmdPowerReboot(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[電網合閘] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        DefenseConfig cfg = StarfallConfig.get().defense();
        var res = PowerGridLogic.tryManualReboot(data.getDefenseStore(), cfg, DefenseManager.isRadarBuilt(data.getStructureRegistry()));
        data.setDirty();
        if (res.ok()) {
            src.sendSuccess(() -> Component.literal("§a[電網合閘] §f" + ("already_online".equals(res.reason()) ? "電網目前已在線。" : "已成功執行手動合閘復電，所有非卸載子系統恢復上線！")), true);
            return 1;
        }
        src.sendFailure(Component.literal("§c[合閘失敗] §f" + res.reason() + "（請先用 /starfall power shed <system> on 卸載負載或啟用備援電池）"));
        return 0;
    }

    private static int cmdPowerBattery(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING) {
            src.sendFailure(Component.literal("§c[備援電池] §f尚未開局定址，無法啟用。"));
            return 0;
        }
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[備援電池] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        DefenseStore.PowerGridState p = data.getDefenseStore().getPower();
        if (p.batteryStabilizeRemainingTicks > 0) {
            src.sendFailure(Component.literal("§e[備援電池] §f目前已在穩壓中（剩餘 " + (p.batteryStabilizeRemainingTicks / 20) + "s），未重複扣款。"));
            return 0;
        }
        if (p.blackoutActive && "disaster".equals(p.blackoutReason)) {
            src.sendFailure(Component.literal("§c[備援電池] §f天災跳電無法以備援電池解除，請使用 /starfall power reboot 合閘復電（未扣款）。"));
            return 0;
        }
        DefenseConfig cfg = StarfallConfig.get().defense();
        long cost = Math.max(0L, cfg.batteryStabilizeCreditsCost());
        if (cost > 0 && !data.getLedger().spendTeamTreasuryCredits(cost)) {
            src.sendFailure(Component.literal("§c[備援電池] §f團隊金庫不足（需 " + cost + " 信用幣）。"));
            return 0;
        }
        PowerGridLogic.activateBatteryStabilize(data.getDefenseStore(), cfg);
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§b[備援電池] §f已啟用 " + cfg.batteryStabilizeSeconds() + "s 緊急穩壓（扣金庫 " + cost + " 信用幣）。"), true);
        return 1;
    }

    private static int cmdPowerShed(CommandSourceStack src, String system, String state) {
        String sLow = state == null ? "" : state.trim().toLowerCase(java.util.Locale.ROOT);
        boolean shed;
        if ("on".equals(sLow) || "true".equals(sLow) || "shed".equals(sLow) || "off_power".equals(sLow)) {
            shed = true;
        } else if ("off".equals(sLow) || "false".equals(sLow) || "restore".equals(sLow) || "online".equals(sLow)) {
            shed = false;
        } else {
            src.sendFailure(Component.literal("用法：/starfall power shed <mffs|cbc|tacz|ae2|helipad|radar> <on|off>"));
            return 0;
        }
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[負載卸載] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        if (!PowerGridLogic.setShed(data.getDefenseStore(), system, shed)) {
            src.sendFailure(Component.literal("無效子系統：" + system + "（可用：mffs, cbc, tacz, ae2, helipad, radar）"));
            return 0;
        }
        if (shed && "tacz".equalsIgnoreCase(system)) {
            TaczTurretService.tickAll(src.getServer(), ow, data, StarfallConfig.get().defense(), false);
        } else if (shed && "mffs".equalsIgnoreCase(system)) {
            data.getDefenseStore().getMffs().fieldPhysicallyActive = false;
            MffsShieldService.clearAllForceFieldBlocksImmediate(ow, data);
        } else if (shed && "ae2".equalsIgnoreCase(system)) {
            Ae2AndHelipadService.tickAe2(ow, data, StarfallConfig.get().defense(), false);
        } else if (shed && "helipad".equalsIgnoreCase(system)) {
            data.getDefenseStore().getHelipad().online = false;
        }
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§e[負載卸載] §f子系統 §b" + system + " §f已設為 " + (shed ? "§c切離省電" : "§a併網供電")), true);
        return 1;
    }

    private static int cmdPowerBlackout(CommandSourceStack src, int seconds) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[天災跳電] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        PowerGridLogic.triggerDisasterBlackout(data.getDefenseStore(), StarfallConfig.get().defense(), seconds, "disaster");
        data.getDefenseStore().getMffs().fieldPhysicallyActive = false;
        data.getDefenseStore().getHelipad().online = false;
        MffsShieldService.clearAllForceFieldBlocksImmediate(ow, data);
        TaczTurretService.tickAll(src.getServer(), ow, data, StarfallConfig.get().defense(), false);
        Ae2AndHelipadService.tickAe2(ow, data, StarfallConfig.get().defense(), false);
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§c[天災跳電] §f已觸發全網跳電 " + seconds + "s（MFFS/CBC/TaCZ/AE2/停機坪離線）。"), true);
        return 1;
    }

    private static int cmdDefenseStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        DefenseStore ds = data.getDefenseStore();
        DefenseStore.PowerGridState p = ds.getPower();
        DefenseStore.MffsShieldState m = ds.getMffs();
        long armedMines = ds.allMinefieldNodes().stream().filter(n -> n.armed).count();
        long assembledCbc = ds.allCbcTurrets().stream().filter(c -> c.assembled).count();
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[基地防禦總覽] §f電網:%s (%d/%dkW) | MFFS:T%d %d/%d HP (%s) | 雷區:%d/%d | CBC:%d/%d | TaCZ:%d (%s) | AE2:%s | 停機坪:%s",
                p.blackoutActive ? "§c跳電" : "§a在線", p.demandKw, p.supplyKw,
                m.tier, m.shieldHp, m.shieldMaxHp, m.fieldPhysicallyActive ? "開啟" : (m.collapsed ? "崩潰" : "待機"),
                armedMines, ds.allMinefieldNodes().size(),
                assembledCbc, ds.allCbcTurrets().size(),
                ds.allTaczTurrets().size(), ds.getTurretFireMode().zhLabel(),
                ds.getAe2().online ? "在線" : "離線",
                ds.getHelipad().online ? "在線" : "離線"
        )), false);
        return 1;
    }

    private static int cmdDefenseMffs(CommandSourceStack src, String action) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        DefenseConfig cfg = StarfallConfig.get().defense();
        DefenseStore.MffsShieldState m = data.getDefenseStore().getMffs();
        String act = action == null ? "status" : action.trim().toLowerCase(java.util.Locale.ROOT);
        if ("on".equals(act)) {
            if (data.getPhase() == CampaignPhase.STAGING) {
                src.sendFailure(Component.literal("§c[MFFS] §f尚未開局定址，無法啟用。"));
                return 0;
            }
            if (data.getPendingDawnRestoreDay() > 0) {
                src.sendFailure(Component.literal("§e[MFFS] §f黎明回溯進行中，請稍候。"));
                return 0;
            }
            m.enabled = true;
            data.setDirty();
            src.sendSuccess(() -> Component.literal("§b[MFFS] §f已啟用四門護盾與核心小穹頂。"), true);
            return 1;
        }
        if ("off".equals(act)) {
            if (data.getPhase() == CampaignPhase.STAGING) {
                src.sendFailure(Component.literal("§c[MFFS] §f尚未開局定址，無法關閉。"));
                return 0;
            }
            if (data.getPendingDawnRestoreDay() > 0) {
                src.sendFailure(Component.literal("§e[MFFS] §f黎明回溯進行中，請稍候。"));
                return 0;
            }
            m.enabled = false;
            m.fieldPhysicallyActive = false;
            MffsShieldService.clearAllForceFieldBlocksImmediate(ow, data);
            data.setDirty();
            src.sendSuccess(() -> Component.literal("§e[MFFS] §f已切入待機省電並降下力場。"), true);
            return 1;
        }
        if ("recharge".equals(act)) {
            if (data.getPhase() == CampaignPhase.STAGING) {
                src.sendFailure(Component.literal("§c[MFFS] §f尚未開局定址，無法充能。"));
                return 0;
            }
            if (data.getPendingDawnRestoreDay() > 0) {
                src.sendFailure(Component.literal("§e[MFFS] §f黎明回溯進行中，請稍候。"));
                return 0;
            }
            if (m.shieldHp >= m.shieldMaxHp && !m.collapsed) {
                src.sendFailure(Component.literal("§e[MFFS] §f護盾已滿血且未崩潰，未扣款。"));
                return 0;
            }
            long cost = Math.max(0L, cfg.mffsEmergencyRechargeCreditsCost());
            if (cost > 0 && !data.getLedger().spendTeamTreasuryCredits(cost)) {
                src.sendFailure(Component.literal("§c[MFFS] §f團隊金庫不足（需 " + cost + " 信用幣）。"));
                return 0;
            }
            m.shieldHp = m.shieldMaxHp;
            m.collapsed = false;
            data.setDirty();
            src.sendSuccess(() -> Component.literal("§a[MFFS] §f已完成緊急充能至 " + m.shieldHp + "/" + m.shieldMaxHp + " HP（扣 " + cost + " 信用幣）。"), true);
            return 1;
        }
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[MFFS 護盾] §fT%d | HP:%d/%d | 啟用:%s | 崩潰:%s | 實體力場:%s | 門盾數:%d | 核心穹頂R=%d | 累計吸傷:%d",
                m.tier, m.shieldHp, m.shieldMaxHp, m.enabled, m.collapsed, m.fieldPhysicallyActive,
                m.gateSpans.size(), m.coreDomeRadius, m.totalAbsorbedDamage
        )), false);
        return 1;
    }

    private static int cmdDefenseMinefield(CommandSourceStack src, String action) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        String act = action == null ? "status" : action.trim().toLowerCase(java.util.Locale.ROOT);
        if ("deploy".equals(act)) {
            if (data.getPhase() == CampaignPhase.STAGING) {
                src.sendFailure(Component.literal("§c[智能雷區] §f尚未開局定址，無法部署。"));
                return 0;
            }
            if (data.getPendingDawnRestoreDay() > 0) {
                src.sendFailure(Component.literal("§e[智能雷區] §f黎明回溯進行中，請稍候。"));
                return 0;
            }
            int n = SmartMinefieldService.deployAroundHqGates(ow, data, StarfallConfig.get().defense());
            src.sendSuccess(() -> Component.literal("§a[智能雷區] §f已於 HQ 四門外圍部署／同步 " + n + " 顆敵我識別感應地雷（前哨不設雷區）。"), true);
            return 1;
        }
        var nodes = data.getDefenseStore().allMinefieldNodes();
        long armed = nodes.stream().filter(nd -> nd.armed).count();
        int triggers = nodes.stream().mapToInt(nd -> nd.triggeredCount).sum();
        int kills = nodes.stream().mapToInt(nd -> nd.killCount).sum();
        src.sendSuccess(() -> Component.literal(String.format(
                "§6[智能雷區] §f節點:%d (武裝中:%d) | 累計觸發:%d | 累計擊殺:%d（僅限 HQ 四門外圍，零友傷零破壞）",
                nodes.size(), armed, triggers, kills
        )), false);
        return 1;
    }

    private static int cmdDefenseTurretStatus(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        DefenseStore ds = data.getDefenseStore();
        src.sendSuccess(() -> Component.literal(String.format(
                "§6[TaCZ 砲塔網] §f登記 %d 座 | 火控模式:%s | 說明:HQ與補給前哨通電無限彈，斷補前哨切換殘彈倒數",
                ds.allTaczTurrets().size(), ds.getTurretFireMode().zhLabel()
        )), false);
        for (DefenseStore.TaczTurretRecord t : ds.allTaczTurrets()) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "  §7- §e%s §fzone=%s gun=%s active=%s reserve=%d shots=%d kills=%d",
                    t.turretId, t.ownerZone, t.gunId, t.active, t.starvedReserveShotsRemaining, t.shotsFired, t.kills
            )), false);
        }
        return 1;
    }

    private static int cmdDefenseTurretMode(CommandSourceStack src, String mode) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[砲塔火控] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        String mLow = mode == null ? "" : mode.trim().toLowerCase(java.util.Locale.ROOT);
        DefenseStore.TurretFireMode parsed;
        if ("balanced".equals(mLow)) {
            parsed = DefenseStore.TurretFireMode.BALANCED;
        } else if ("ap".equals(mLow)) {
            parsed = DefenseStore.TurretFireMode.AP;
        } else if ("aa".equals(mLow)) {
            parsed = DefenseStore.TurretFireMode.AA;
        } else {
            src.sendFailure(Component.literal("用法：/starfall defense turret mode <balanced|ap|aa>"));
            return 0;
        }
        data.getDefenseStore().setTurretFireMode(parsed);
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§b[砲塔火控] §f已切換為「§e" + parsed.zhLabel() + "§f」(" + parsed.id() + ")。"), true);
        return 1;
    }

    private static int cmdDefenseTurretDeploy(CommandSourceStack src, String zone, String gunId) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPhase() == CampaignPhase.STAGING || data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§c[TaCZ 部署失敗] §f尚未開局定址或黎明回溯進行中。"));
            return 0;
        }
        Vec3 pos = src.getPosition();
        DefenseStore.TaczTurretRecord rec = TaczTurretService.deployTurret(
                ow, data, StarfallConfig.get().defense(), zone, pos.x, pos.y, pos.z, gunId
        );
        if (rec == null) {
            src.sendFailure(Component.literal("§c[TaCZ 部署失敗] §f區域無效、已達砲塔數量上限或無法生成實體。"));
            return 0;
        }
        src.sendSuccess(() -> Component.literal("§a[TaCZ 部署] §f已部署 " + rec.turretId + " @ " + rec.ownerZone + " (" + rec.gunId + ")。"), true);
        return 1;
    }

    private static int cmdDefenseTurretReclaim(CommandSourceStack src, String turretId) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[TaCZ 回收失敗] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        if (!TaczTurretService.reclaimTurret(ow, data, turretId)) {
            src.sendFailure(Component.literal("§c[TaCZ 回收失敗] §f找不到砲塔 " + turretId));
            return 0;
        }
        src.sendSuccess(() -> Component.literal("§a[TaCZ 回收] §f已安全無損回收 " + turretId + "。"), true);
        return 1;
    }

    private static int cmdDefenseCbcStatus(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        var list = data.getDefenseStore().allCbcTurrets();
        src.sendSuccess(() -> Component.literal("§6[CBC 系統砲塔] §f共 " + list.size() + " 座（零友傷、零方塊毀損、生存防拆零掉落）"), false);
        for (DefenseStore.CbcTurretRecord c : list) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "  §7- §e%s §frole=%s (%d,%d,%d) assembled=%s yaw=%.1f pitch=%.1f shots=%d reasm=%d",
                    c.turretId, c.role, c.mountX, c.mountY, c.mountZ, c.assembled, c.yawDeg, c.pitchDeg, c.shotsFired, c.reassembleCount
            )), false);
        }
        return 1;
    }

    private static int cmdDefenseCbcReassemble(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[CBC 重組] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        int ok = CbcTurretService.reassembleAll(ow, data);
        src.sendSuccess(() -> Component.literal("§a[CBC 重組] §f已完成 " + ok + " 座系統 CBC 砲座組裝校準。"), true);
        return 1;
    }

    private static int cmdDefenseCbcRole(CommandSourceStack src, String turretId, String role) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        if (data.getPendingDawnRestoreDay() > 0) {
            src.sendFailure(Component.literal("§e[CBC 切換] §f黎明回溯進行中，請稍候。"));
            return 0;
        }
        DefenseStore.CbcTurretRecord rec = data.getDefenseStore().getCbcTurret(turretId);
        if (rec == null) {
            src.sendFailure(Component.literal("找不到 CBC 砲塔：" + turretId));
            return 0;
        }
        String rLow = role == null ? "" : role.trim().toLowerCase(java.util.Locale.ROOT);
        String nextRole;
        if ("aa".equals(rLow) || "friendly_aa".equals(rLow)) {
            nextRole = "friendly_aa";
        } else if ("ag".equals(rLow) || "friendly_ag".equals(rLow)) {
            nextRole = "friendly_ag";
        } else {
            src.sendFailure(Component.literal("用法：/starfall defense cbc role <id> <ag|aa>"));
            return 0;
        }
        int reactorTier = data.getDefenseStore().getPower().reactorTier;
        if (reactorTier < 1 || !rec.enabled) {
            src.sendFailure(Component.literal("§c[CBC 切換] §f砲塔目前未啟用或反應爐尚未達 T1。"));
            return 0;
        }
        if ("friendly_aa".equals(nextRole) && reactorTier < 2) {
            src.sendFailure(Component.literal("§c[CBC 切換] §f防空模式 (AA) 需反應爐達 T2 以上（目前 T" + reactorTier + "）。"));
            return 0;
        }
        String prevRole = rec.role;
        rec.role = nextRole;
        boolean ok = CbcTurretService.spawnAndAssemble(ow, rec);
        if (!ok) {
            rec.role = prevRole;
            if (!rec.assembled) {
                CbcTurretService.spawnAndAssemble(ow, rec);
            }
            data.setDirty();
            src.sendFailure(Component.literal("§c[CBC 切換] §f區塊未載入或組裝失敗，已保留原模式 " + prevRole + "。"));
            return 0;
        }
        data.setDirty();
        src.sendSuccess(() -> Component.literal("§a[CBC 切換] §f" + turretId + " -> " + rec.role + " (assembled=true)"), true);
        return 1;
    }

    private static int cmdDefenseAe2Status(CommandSourceStack src) {
        DefenseStore.Ae2StorageState a = CampaignSavedData.get(src.getServer().overworld()).getDefenseStore().getAe2();
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[B1 AE2 倉儲] §f在線:%s | 物流階級:T%d | 磁碟機:(%d,%d,%d) located=%s | 元件:%d (%s) | 注入FE:%d",
                a.online, a.logisticsTier, a.driveX, a.driveY, a.driveZ, a.driveLocated, a.installedCells, a.installedCellItemId, a.lastEnergyInjectedFe
        )), false);
        return 1;
    }

    private static int cmdDefenseHelipadStatus(CommandSourceStack src) {
        DefenseStore.HelipadServiceState h = CampaignSavedData.get(src.getServer().overworld()).getDefenseStore().getHelipad();
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[停機坪服務] §f在線:%s | 座標:(%d,%d,%d) | 免費補油:%d | 付費修補:%d | 付費補彈:%d | 累計扣金庫:%d | 餘額不足略過:%d",
                h.online, h.padX, h.padY, h.padZ, h.totalRefuels, h.totalRepairs, h.totalRearms, h.totalCreditsCharged, h.insufficientFundsSkips
        )), false);
        return 1;
    }

    // --- Phase 5 Commands: /starfall guard | shop | class ---

    private static int cmdGuardStatus(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        CompanionAndMerchantStore store = data.getCompanionStore();
        CompanionConfig cfg = StarfallConfig.get().companions();
        StructureRegistry.StructureEntry br = data.getStructureRegistry().findBySlot("barracks_quarters");
        int tier = br != null ? br.tier() : 0;
        int cap = cfg.perPlayerCap(tier);
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "§b[隨從衛隊] §f全服存活: %d/%d | 兵營階級: T%d (每人上限 %d) | tickMs=%.3f",
                    store.countAliveGlobal(), cfg.globalMaxCompanions(), tier, cap, CompanionAndMerchantManager.getLastTickMs()
            )), false);
            return 1;
        }
        List<CompanionAndMerchantStore.CompanionRecord> owned = store.listCompanionsByOwner(sp.getUUID());
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[個人隨從編制] §f%d/%d 名（全服 %d/%d | 兵營 T%d）",
                owned.size(), cap, store.countAliveGlobal(), cfg.globalMaxCompanions(), tier
        )), false);
        for (CompanionAndMerchantStore.CompanionRecord r : owned) {
            CompanionConfig.RoleDef rd = cfg.role(r.roleId);
            src.sendSuccess(() -> Component.literal(String.format(
                    "§7- [%s] %s | 指令:%s | FSM:%s | HP:%.0f/%.0f | 彈匣:%d/%d",
                    r.id, rd != null ? rd.label() : r.roleId, r.order.name(), r.fsmState.name(),
                    r.hp, r.maxHp, r.ammoInMag, rd != null ? rd.magSize() : 30
            )), false);
        }
        return 1;
    }

    private static int cmdGuardHire(CommandSourceStack src, String role) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可招募隨從。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = CompanionAiService.hireCompanion(sp, role);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdGuardDismiss(CommandSourceStack src, String target) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可遣散隨從。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = CompanionAiService.dismissCompanion(sp, target);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdGuardOrder(CommandSourceStack src, CompanionAndMerchantStore.CompanionOrder order) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可下達隨從指令。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = CompanionAiService.setOwnerOrder(sp, order);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdGuardRecall(CommandSourceStack src) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可召回隨從。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = CompanionAiService.recallOwnerSquad(sp, false);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdGuardTransfer(CommandSourceStack src, String id, ServerPlayer target) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可移交隨從。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = CompanionAiService.transferCompanion(sp, id, target);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdShopList(CommandSourceStack src, String merchantId) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            MerchantConfig.MerchantDef m = StarfallConfig.get().merchants().merchant(merchantId);
            if (m == null) {
                src.sendFailure(Component.literal("§c未知商人：" + merchantId));
                return 0;
            }
            src.sendSuccess(() -> Component.literal("§6[" + m.label() + "] §f商品數: " + m.offers().size()), false);
            return 1;
        }
        BaseMerchantService.sendClickableMerchantMenu(sp, merchantId);
        return 1;
    }

    private static int cmdShopBuy(CommandSourceStack src, String merchantId, String offerId) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可購買商品。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = BaseMerchantService.executeBuy(sp, merchantId, offerId);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdShopRefill(CommandSourceStack src) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可使用智慧補彈。"));
            return 0;
        }
        ClassLoadoutAndRefillService.RefillOutcome out = ClassLoadoutAndRefillService.executeSmartRefill(sp);
        if (out.ok()) {
            src.sendSuccess(() -> Component.literal("§a[智慧補給] §f" + out.message()), false);
            return 1;
        }
        src.sendFailure(Component.literal("§c[智慧補給] §f" + out.message()));
        return 0;
    }

    private static int cmdShopHeal(CommandSourceStack src) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可接受治療。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = BaseMerchantService.executeMedbayHeal(sp);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdClassList(CommandSourceStack src) {
        MerchantConfig mCfg = StarfallConfig.get().merchants();
        src.sendSuccess(() -> Component.literal("§b[六大職業戰術背架] §f可切換職業："), false);
        for (MerchantConfig.ClassRigDef d : mCfg.classes().values()) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "§7- %s (%s) | 移速+%.0f%% 護甲+%.0f 抗擊退+%.0f%% 抗爆x%.2f 救援x%.2f 遠程x%.2f",
                    d.classId(), d.label(), d.speedBonus() * 100.0, d.armorBonus(),
                    d.knockbackResistance() * 100.0, d.blastDamageMult(), d.reviveSpeedMult(), d.rangedHostileDamageMult()
            )), false);
        }
        return 1;
    }

    private static int cmdClassStatus(CommandSourceStack src) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            return cmdClassList(src);
        }
        String cid = ClassLoadoutAndRefillService.getCurrentClassId(sp);
        MerchantConfig.ClassRigDef def = StarfallConfig.get().merchants().classRig(cid);
        String rig = ClassLoadoutAndRefillService.readEquippedRigItemId(sp);
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[當前職業] §e%s §7(%s) | Curios 槽位: %s",
                def != null ? def.label() : cid, cid, rig.isEmpty() ? "(未掛載)" : rig
        )), false);
        return 1;
    }

    private static int cmdClassSwitch(CommandSourceStack src, String classId) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可切換職業背架。"));
            return 0;
        }
        CoreCampaignManager.ActionResult res = ClassLoadoutAndRefillService.switchClass(sp, classId, false);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    // --- Phase 6 Warfront, Weather, Blood Moon, Outpost & HVT Contract Commands ---

    private static int cmdSquadStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        WarfrontStore ws = data.getWarfrontStore();
        WarfrontConfig cfg = StarfallConfig.get().warfront();
        var threat = WarfrontDirectorLogic.computeThreatScore(data.getStructureRegistry(), ws, data.getDayNumber(), cfg);
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[戰區兵營小隊] §f姿態=%s%s | 友軍步兵=%d/%d 裝甲=%d/%d | 敵軍步兵=%d/%d 載具=%d/%d | 矛頭充能=%.0f%% | 威脅=%.2f (T%d) | 交火熱點=%s",
                ws.getFriendlyOrder().name(),
                ws.getFriendlyOrder() == WarfrontStore.FriendlyGlobalOrder.ASSAULT ? "->" + ws.getAssaultTargetOutpostId() : "",
                ws.countAliveFriendlySquadInfantry(), cfg.maxActiveFriendlySquadUnits(),
                ws.countAliveUnits(WarfrontStore.Faction.FRIENDLY, true), cfg.maxActiveFriendlySpearheadVehicles(),
                ws.countAliveEnemyRegularUnits(), cfg.maxActiveEnemyUnits(),
                ws.countAliveUnits(WarfrontStore.Faction.ENEMY, true), cfg.maxActiveEnemyVehicles(),
                ws.getSpearheadChargeRatio() * 100.0,
                threat.score(), threat.threatTier(),
                com.starfall.bastion.warfront.WarfrontSquadAiService.getLastFlashpointSummary()
        )), false);
        return 1;
    }

    private static int cmdSquadOrder(CommandSourceStack src, String order, String targetOutpostId) {
        ServerLevel ow = src.getServer().overworld();
        var res = WarfrontManager.setSquadOrder(ow, CampaignSavedData.get(ow), order, targetOutpostId);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdSquadSpearhead(CommandSourceStack src, String targetOutpostId) {
        ServerLevel ow = src.getServer().overworld();
        var res = WarfrontManager.launchSpearhead(ow, CampaignSavedData.get(ow), targetOutpostId);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdSquadBoostSpearhead(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        var res = WarfrontManager.boostSpearhead(src.getPlayer(), ow, CampaignSavedData.get(ow));
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdWeatherStatus(CommandSourceStack src) {
        WarfrontStore.WeatherState w = CampaignSavedData.get(src.getServer().overworld()).getWarfrontStore().getWeather();
        src.sendSuccess(() -> Component.literal(String.format(
                "§b[戰場氣象] §f當前=%s | 剩餘=%ds | 血月=%s",
                w.activeWeather, w.weatherRemainingTicks / 20, w.bloodMoonActive ? "啟用(Day " + w.bloodMoonDay + ")" : "否"
        )), false);
        return 1;
    }

    private static int cmdWeatherTrigger(CommandSourceStack src, String kind) {
        ServerLevel ow = src.getServer().overworld();
        String active = WeatherAndBloodMoonService.triggerWeather(src.getServer(), ow, CampaignSavedData.get(ow), kind, 2400);
        src.sendSuccess(() -> Component.literal("§a[氣象觸發] §f已切換為：" + active), true);
        return 1;
    }

    private static int cmdBloodMoonStatus(CommandSourceStack src) {
        CampaignSavedData data = CampaignSavedData.get(src.getServer().overworld());
        WarfrontStore.WeatherState w = data.getWarfrontStore().getWeather();
        int period = StarfallConfig.get().warfront().bloodMoonPeriodDays(data.getDifficulty().id());
        src.sendSuccess(() -> Component.literal(String.format(
                "§4[血月狀態] §f啟用=%s | 當前難度週期=每 %d 天", w.bloodMoonActive, period
        )), false);
        return 1;
    }

    private static int cmdBloodMoonTrigger(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        WeatherAndBloodMoonService.triggerBloodMoon(src.getServer(), ow, CampaignSavedData.get(ow), true);
        src.sendSuccess(() -> Component.literal("§4[血月觸發] §f已強制啟動血月越線空海特襲！"), true);
        return 1;
    }

    private static int cmdBloodMoonStop(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        WeatherAndBloodMoonService.stopBloodMoon(src.getServer(), ow, CampaignSavedData.get(ow));
        src.sendSuccess(() -> Component.literal("§a[血月結束] §f已解除血月狀態。"), true);
        return 1;
    }

    private static int cmdOutpostStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        CampaignSavedData data = CampaignSavedData.get(ow);
        WarfrontStore ws = data.getWarfrontStore();
        OutpostContestAndContractService.syncOutpostsFromRegistry(data);
        src.sendSuccess(() -> Component.literal("§6[戰線前哨拉鋸與熱區狀態] 共 " + ws.allOutposts().size() + " 座 | 交火熱點="
                + com.starfall.bastion.warfront.WarfrontSquadAiService.getLastFlashpointSummary() + "："), false);
        for (WarfrontStore.OutpostWarState st : ws.allOutposts()) {
            int gar = ws.countAliveGarrisonForOutpost(st.outpostId);
            src.sendSuccess(() -> Component.literal(String.format(
                    "§7- %s | %s T%d | 駐軍=%d | 熱區=%.0f | 完整度=%.0f%%%s | 佔領=%.0f%%",
                    st.outpostId,
                    st.owner == WarfrontStore.Faction.FRIENDLY ? "§a友方" : "§c敵方",
                    st.tier, gar, st.laneHeat, st.integrityRatio * 100.0,
                    st.disabled ? " §4[失能]" : "",
                    st.contestProgress
            )), false);
        }
        return 1;
    }

    private static int cmdContractStatus(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        WarfrontStore.ContractState cs = CampaignSavedData.get(ow).getWarfrontStore().getContract();
        long now = ow.getGameTime();
        if (cs.active) {
            src.sendSuccess(() -> Component.literal(String.format(
                    "§6[HVT 合約進行中] §f%s (T%d) | 進度=%d/%d | 座標=(%d,%d,%d) | 剩餘=%ds",
                    cs.contractType, cs.tier, cs.progress, cs.goal, cs.targetX, cs.targetY, cs.targetZ, cs.remainingTicks / 20
            )), false);
        } else {
            long c1 = Math.max(0L, (cs.tierCooldownUntilGameTime.getOrDefault(1, 0L) - now + 19L) / 20L);
            long c2 = Math.max(0L, (cs.tierCooldownUntilGameTime.getOrDefault(2, 0L) - now + 19L) / 20L);
            long c3 = Math.max(0L, (cs.tierCooldownUntilGameTime.getOrDefault(3, 0L) - now + 19L) / 20L);
            src.sendSuccess(() -> Component.literal(String.format(
                    "§b[白日 HVT 合約] §f無進行中｜累計完成=%d｜獨立冷卻: T1=%ds T2=%ds T3=%ds",
                    cs.completedCount, c1, c2, c3
            )), false);
        }
        return 1;
    }

    private static int cmdContractAccept(CommandSourceStack src, String type) {
        ServerPlayer sp = src.getPlayer();
        if (sp == null) {
            src.sendFailure(Component.literal("§c僅玩家可接取白日 HVT 合約。"));
            return 0;
        }
        var res = OutpostContestAndContractService.acceptContract(sp, type);
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }

    private static int cmdContractAbandon(CommandSourceStack src) {
        ServerLevel ow = src.getServer().overworld();
        var res = OutpostContestAndContractService.abandonContract(src.getServer(), ow, CampaignSavedData.get(ow), "玩家主動放棄合約。");
        replyAction(src, res);
        return res.ok() ? 1 : 0;
    }
}
