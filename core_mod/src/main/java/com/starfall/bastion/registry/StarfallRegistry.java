package com.starfall.bastion.registry;

import com.starfall.bastion.construction.AmmoSupplyCrateBlockEntity;
import com.starfall.bastion.construction.ArtilleryAmmoBoxMenu;
import com.starfall.bastion.core.CoreCampaignManager;
import com.starfall.bastion.core.DownedAndRelicManager;
import com.starfall.bastion.logistics.RawOreCrateBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.Containers;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.BlockHitResult;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredItem;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class StarfallRegistry {
    public static final String MOD_ID = "starfall_bastion";

    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(MOD_ID);
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(MOD_ID);
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, MOD_ID);
    public static final DeferredRegister<CreativeModeTab> CREATIVE_TABS =
            DeferredRegister.create(Registries.CREATIVE_MODE_TAB, MOD_ID);

    // --- Items (ported from legacy startup_scripts + Phase 0 injector) ---
    public static final DeferredItem<Item> REPAIR_HAMMER = ITEMS.register("repair_hammer",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7普通右鍵：設定拉線起終點／修復載具",
                    "§eShift+長按右鍵：敲建施工中工地／補彈／翻正",
                    "§7Shift+滾輪切模式 | V切樣式 | H切高度"));
    public static final DeferredItem<Item> SAPPER_SHOVEL = ITEMS.register("sapper_shovel",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7普通右鍵：設定戰壕節點（雙擊末點或 Enter 開工）",
                    "§eShift+長按右鍵：挖掘施工中戰壕",
                    "§7左鍵退回節點 | 滾輪調寬 | Shift+滾輪調深 | V/Alt+滾輪切模式"));
    public static final DeferredItem<Item> SAPPER_AXE = ITEMS.register("sapper_axe",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7右鍵／左鍵：快速清除樹木花草與道路誤放鐵絲網",
                    "§c受保護基地建築、玩家牆體與 Y<50 地殼紅線禁破"));
    public static final DeferredItem<Item> REFINED_ALLOY_INGOT = ITEMS.register("refined_alloy_ingot",
            () -> new Item(new Item.Properties().stacksTo(64).rarity(Rarity.UNCOMMON)));
    public static final DeferredItem<Item> AIRDROP_BEACON = ITEMS.register("airdrop_beacon",
            () -> new Item(new Item.Properties().stacksTo(16).rarity(Rarity.RARE)));
    public static final DeferredItem<Item> ARTILLERY_BEACON = ITEMS.register("artillery_beacon",
            () -> new Item(new Item.Properties().stacksTo(16).rarity(Rarity.RARE)));
    public static final DeferredItem<Item> TACTICAL_PHONE = ITEMS.register("tactical_phone",
            () -> new Item(new Item.Properties().stacksTo(1).rarity(Rarity.RARE)));
    public static final DeferredItem<Item> TIMED_C4 = ITEMS.register("timed_c4",
            () -> new Item(new Item.Properties().stacksTo(8).rarity(Rarity.RARE)));
    public static final DeferredItem<Item> RATION_CAN = ITEMS.register("ration_can",
            () -> new TooltipItem(new Item.Properties().stacksTo(16).rarity(Rarity.COMMON)
                    .food(new FoodProperties.Builder()
                            .nutrition(0)
                            .saturationModifier(0.0f)
                            .alwaysEdible()
                            .effect(() -> new MobEffectInstance(MobEffects.REGENERATION, 160, 0), 1.0f)
                            .build()),
                    "§7戰地醫療營養口糧（硬核純醫療環境專用）",
                    "§a隨時可食用：緩慢恢復生命（生命回復 I，8 秒）"));
    public static final DeferredItem<Item> FLARE = ITEMS.register("flare",
            () -> new Item(new Item.Properties().stacksTo(16).rarity(Rarity.UNCOMMON)));
    public static final DeferredItem<Item> NVG_GOGGLES = ITEMS.register("nvg_goggles",
            () -> new Item(new Item.Properties().stacksTo(1).rarity(Rarity.RARE)));
    public static final DeferredItem<Item> RIG_ASSAULT = ITEMS.register("rig_assault",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7突擊步槍兵戰術背架（Curios 兵種槽）",
                    "§a移速 +8% | 護甲 +2 | 遠程對敵傷 +5%"));
    public static final DeferredItem<Item> RIG_SAPPER = ITEMS.register("rig_sapper",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7前線工兵破障背架（Curios 兵種槽）",
                    "§a護甲 +4 | 抗爆 +25% | 挖掘急迫 I"));
    public static final DeferredItem<Item> RIG_MEDIC = ITEMS.register("rig_medic",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7戰地醫護救援背架（Curios 兵種槽）",
                    "§a移速 +10% | 護甲 +2 | 救援隊友 +75%"));
    public static final DeferredItem<Item> RIG_HEAVY = ITEMS.register("rig_heavy",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7重裝火力供彈背架（Curios 兵種槽）",
                    "§a護甲 +6 | 抗擊退 +45% | 抗爆 +15%"));
    public static final DeferredItem<Item> RIG_AT = ITEMS.register("rig_at",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7反裝甲手防爆背架（Curios 兵種槽）",
                    "§a護甲 +4 | 抗擊退 +25% | 抗爆 +45%"));
    public static final DeferredItem<Item> RIG_MARKSMAN = ITEMS.register("rig_marksman",
            () -> new TooltipItem(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON),
                    "§7精準射手輕裝背架（Curios 兵種槽）",
                    "§a移速 +12% | 護甲 +1 | 遠程對敵傷 +20%"));
    public static final DeferredItem<Item> SELF_REVIVE_INJECTOR = ITEMS.register("self_revive_injector",
            () -> new SelfReviveInjectorItem(new Item.Properties().stacksTo(4).rarity(Rarity.RARE)));

    // --- Blocks ---
    public static final DeferredBlock<Block> REFINED_ALLOY_CRATE = registerCrateBlock("refined_alloy_crate", SoundType.METAL, 2.0f, 6.0f, 1, false,
            "§7精煉完成的高純度合金貨箱（潛行空手右鍵可雙手搬運）");
    public static final DeferredBlock<Block> RAW_ORE_CRATE = BLOCKS.register("raw_ore_crate",
            () -> new RawOreCrateBlock(BlockBehaviour.Properties.of()
                    .sound(SoundType.METAL)
                    .strength(2.2f, 6.0f)));
    public static final DeferredItem<BlockItem> RAW_ORE_CRATE_ITEM = ITEMS.register("raw_ore_crate",
            () -> new RawOreCrateBlockItem(RAW_ORE_CRATE.get(), new Item.Properties().stacksTo(1)));
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<RawOreCrateBlockEntity>> RAW_ORE_CRATE_BE =
            BLOCK_ENTITIES.register("raw_ore_crate",
                    () -> BlockEntityType.Builder.of(RawOreCrateBlockEntity::new, RAW_ORE_CRATE.get()).build(null));
    public static final DeferredBlock<Block> UPKEEP_SUPPLY_CRATE = registerCrateBlock("upkeep_supply_crate", SoundType.METAL, 2.0f, 6.0f, 1, false,
            "§7前哨站維護補給貨箱（送至友方哨站貨台補充維護度）",
            "§e潛行空手右鍵可雙手搬運，禁止搭機空運");
    public static final DeferredBlock<Block> AMMO_SUPPLY_CRATE = BLOCKS.register("ammo_supply_crate",
            () -> new AmmoSupplyCrateBlock(BlockBehaviour.Properties.of()
                    .sound(SoundType.METAL)
                    .strength(2.0f, 6.0f)));
    public static final DeferredItem<BlockItem> AMMO_SUPPLY_CRATE_ITEM = ITEMS.register("ammo_supply_crate",
            () -> new TooltipBlockItem(AMMO_SUPPLY_CRATE.get(), new Item.Properties().stacksTo(1),
                    "§7右鍵打開：0-6 格存放彈藥，最右 2 格可購買 AP 穿甲彈 / HE 高爆彈"));
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<AmmoSupplyCrateBlockEntity>> AMMO_SUPPLY_CRATE_BE =
            BLOCK_ENTITIES.register("ammo_supply_crate",
                    () -> BlockEntityType.Builder.of(AmmoSupplyCrateBlockEntity::new, AMMO_SUPPLY_CRATE.get()).build(null));
    public static final DeferredBlock<Block> MEDICAL_SUPPLY_CRATE = registerCrateBlock("medical_supply_crate", SoundType.METAL, 1.8f, 5.0f, 1, false);
    public static final DeferredBlock<Block> FOXHOLE_CRATE = registerCrateBlock("foxhole_crate", SoundType.WOOD, 1.5f, 4.0f, 1, false,
            "§7走廊外亦可部署 5×5 快速散兵坑掩體（落箱即鋪底板）",
            "§e部署後以建築槌 Shift+長按右鍵 敲 2 下完工");
    public static final DeferredBlock<Block> BUNKER_CRATE = registerCrateBlock("bunker_crate", SoundType.METAL, 2.5f, 8.0f, 1, false,
            "§7於 180m 走廊內部署 7×7 鋼板掩體堡壘（需 30 信用幣）",
            "§e部署後以建築槌 Shift+長按右鍵 漸進敲建");
    public static final DeferredBlock<Block> FORT_FRAME = registerCrateBlock("fort_frame", SoundType.METAL, 1.5f, 4.0f, 16, true,
            "§7系統工地鷹架／施工標記（一般無需手動放置）");
    public static final DeferredBlock<Block> MG_EMPLACEMENT = registerCrateBlock("mg_emplacement", SoundType.METAL, 2.5f, 8.0f, 1, false,
            "§7於 180m 走廊內部署高台重機槍陣地（fcp:empl_m2）",
            "§e完工後修復模式對槍體 Shift+右鍵 可消費補彈");
    public static final DeferredBlock<Block> FIELD_ARTILLERY = registerCrateBlock("field_artillery", SoundType.METAL, 3.0f, 10.0f, 1, false,
            "§7於 180m 走廊內部署野戰火砲陣地（fcp:empl_zis3）",
            "§e完工附 1 發砲膛彈＋內建彈藥箱 4 發高爆備彈（支援箱內購買）");

    public static final DeferredBlock<BastionCoreBlock> BASTION_CORE = BLOCKS.register("bastion_core",
            () -> new BastionCoreBlock(BlockBehaviour.Properties.of()
                    .sound(SoundType.METAL)
                    .strength(-1.0f, 3600000.0f)
                    .pushReaction(PushReaction.BLOCK)
                    .noLootTable()));
    public static final DeferredItem<BlockItem> BASTION_CORE_ITEM = ITEMS.register("bastion_core",
            () -> new BlockItem(BASTION_CORE.get(), new Item.Properties().stacksTo(1).rarity(Rarity.EPIC)));

    public static final DeferredBlock<FoxholeRelicCrateBlock> FOXHOLE_RELIC_CRATE = BLOCKS.register("foxhole_relic_crate",
            () -> new FoxholeRelicCrateBlock(BlockBehaviour.Properties.of()
                    .sound(SoundType.METAL)
                    .strength(-1.0f, 3600000.0f)
                    .pushReaction(PushReaction.BLOCK)
                    .noLootTable()));
    public static final DeferredItem<BlockItem> FOXHOLE_RELIC_CRATE_ITEM = ITEMS.register("foxhole_relic_crate",
            () -> new BlockItem(FOXHOLE_RELIC_CRATE.get(), new Item.Properties().stacksTo(1).rarity(Rarity.RARE)));

    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<FoxholeRelicCrateBlockEntity>> FOXHOLE_RELIC_CRATE_BE =
            BLOCK_ENTITIES.register("foxhole_relic_crate",
                    () -> BlockEntityType.Builder.of(FoxholeRelicCrateBlockEntity::new, FOXHOLE_RELIC_CRATE.get()).build(null));

    public static final DeferredHolder<CreativeModeTab, CreativeModeTab> MAIN_TAB = CREATIVE_TABS.register("main",
            () -> CreativeModeTab.builder()
                    .title(Component.translatable("itemGroup.starfall_bastion"))
                    .icon(() -> new ItemStack(REFINED_ALLOY_INGOT.get()))
                    .displayItems((params, output) -> {
                        output.accept(REPAIR_HAMMER.get());
                        output.accept(SAPPER_SHOVEL.get());
                        output.accept(SAPPER_AXE.get());
                        output.accept(REFINED_ALLOY_INGOT.get());
                        output.accept(RAW_ORE_CRATE.get());
                        output.accept(REFINED_ALLOY_CRATE.get());
                        output.accept(UPKEEP_SUPPLY_CRATE.get());
                        output.accept(AMMO_SUPPLY_CRATE.get());
                        output.accept(MEDICAL_SUPPLY_CRATE.get());
                        output.accept(FOXHOLE_CRATE.get());
                        output.accept(BUNKER_CRATE.get());
                        output.accept(FORT_FRAME.get());
                        output.accept(MG_EMPLACEMENT.get());
                        output.accept(FIELD_ARTILLERY.get());
                        output.accept(SELF_REVIVE_INJECTOR.get());
                        output.accept(AIRDROP_BEACON.get());
                        output.accept(ARTILLERY_BEACON.get());
                        output.accept(TACTICAL_PHONE.get());
                        output.accept(TIMED_C4.get());
                        output.accept(RATION_CAN.get());
                        output.accept(FLARE.get());
                        output.accept(NVG_GOGGLES.get());
                        output.accept(RIG_ASSAULT.get());
                        output.accept(RIG_SAPPER.get());
                        output.accept(RIG_MEDIC.get());
                        output.accept(RIG_HEAVY.get());
                        output.accept(RIG_AT.get());
                        output.accept(RIG_MARKSMAN.get());
                    })
                    .build());

    private StarfallRegistry() {}

    public static void register(IEventBus modBus) {
        BLOCKS.register(modBus);
        ITEMS.register(modBus);
        BLOCK_ENTITIES.register(modBus);
        CREATIVE_TABS.register(modBus);
    }

    private static DeferredBlock<Block> registerCrateBlock(
            String name,
            SoundType sound,
            float hardness,
            float resistance,
            int stackSize,
            boolean noCollision,
            String... tooltips
    ) {
        DeferredBlock<Block> blk = BLOCKS.register(name, () -> {
            BlockBehaviour.Properties props = BlockBehaviour.Properties.of()
                    .sound(sound)
                    .strength(hardness, resistance);
            if (noCollision) {
                props = props.noCollission().noOcclusion();
            }
            return new Block(props);
        });
        ITEMS.register(name, () -> tooltips.length > 0
                ? new TooltipBlockItem(blk.get(), new Item.Properties().stacksTo(stackSize), tooltips)
                : new BlockItem(blk.get(), new Item.Properties().stacksTo(stackSize)));
        return blk;
    }

    // --- Custom Block & Item Classes ---

    public static final class TooltipItem extends Item {
        private final String[] lines;

        public TooltipItem(Properties properties, String... lines) {
            super(properties);
            this.lines = lines;
        }

        @Override
        public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> tooltipComponents, TooltipFlag tooltipFlag) {
            super.appendHoverText(stack, context, tooltipComponents, tooltipFlag);
            for (String line : lines) {
                tooltipComponents.add(Component.literal(line));
            }
        }
    }

    public static final class TooltipBlockItem extends BlockItem {
        private final String[] lines;

        public TooltipBlockItem(Block block, Properties properties, String... lines) {
            super(block, properties);
            this.lines = lines;
        }

        @Override
        public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> tooltipComponents, TooltipFlag tooltipFlag) {
            super.appendHoverText(stack, context, tooltipComponents, tooltipFlag);
            for (String line : lines) {
                tooltipComponents.add(Component.literal(line));
            }
            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
            if (cd != null && cd.contains("starfall_no_initial_ammo") && cd.copyTag().getBoolean("starfall_no_initial_ammo")) {
                tooltipComponents.add(Component.literal("§c已拆封：重放不附免費初始彈藥（可於箱內購買補彈）"));
            }
        }
    }

    public static final class RawOreCrateBlock extends Block implements EntityBlock {
        public RawOreCrateBlock(Properties properties) {
            super(properties);
        }

        @Override
        public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
            return new RawOreCrateBlockEntity(pos, state);
        }

        @Override
        public void setPlacedBy(Level level, BlockPos pos, BlockState state, net.minecraft.world.entity.LivingEntity placer, ItemStack stack) {
            super.setPlacedBy(level, pos, state, placer, stack);
            if (!level.isClientSide() && level.getBlockEntity(pos) instanceof RawOreCrateBlockEntity be) {
                be.applyFromItemStack(stack);
            }
        }
    }

    public static final class RawOreCrateBlockItem extends BlockItem {
        public RawOreCrateBlockItem(Block block, Properties properties) {
            super(block, properties);
        }

        @Override
        public void appendHoverText(ItemStack stack, Item.TooltipContext context, List<Component> tooltipComponents, TooltipFlag tooltipFlag) {
            super.appendHoverText(stack, context, tooltipComponents, tooltipFlag);
            int tier = 1;
            int yield = 4;
            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
            if (cd != null) {
                CompoundTag t = cd.copyTag();
                if (t.contains(RawOreCrateBlockEntity.TAG_TIER)) {
                    tier = Math.max(1, Math.min(5, t.getInt(RawOreCrateBlockEntity.TAG_TIER)));
                }
                if (t.contains(RawOreCrateBlockEntity.TAG_YIELD) && t.getInt(RawOreCrateBlockEntity.TAG_YIELD) > 0) {
                    yield = t.getInt(RawOreCrateBlockEntity.TAG_YIELD);
                }
            }
            tooltipComponents.add(Component.literal("§7礦脈純度階級：§eT" + tier + " §7| 可精煉合金：§a" + yield + " 錠"));
            tooltipComponents.add(Component.literal("§e潛行空手右鍵雙手搬運至補給卡車或 HQ 物流碼頭"));
        }
    }

    public static final class AmmoSupplyCrateBlock extends Block implements EntityBlock {
        public AmmoSupplyCrateBlock(Properties properties) {
            super(properties);
        }

        @Override
        public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
            return new AmmoSupplyCrateBlockEntity(pos, state);
        }

        @Override
        protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
            if (level.isClientSide()) {
                return InteractionResult.SUCCESS;
            }
            if (player instanceof ServerPlayer sp && level.getBlockEntity(pos) instanceof AmmoSupplyCrateBlockEntity box) {
                sp.openMenu(new SimpleMenuProvider(
                        (cid, inv, p) -> new ArtilleryAmmoBoxMenu(cid, inv, box),
                        Component.literal("軍需彈藥補給箱")
                ));
            }
            return InteractionResult.CONSUME;
        }

        @Override
        protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState newState, boolean movedByPiston) {
            if (!state.is(newState.getBlock())) {
                if (!level.isClientSide() && level.getBlockEntity(pos) instanceof AmmoSupplyCrateBlockEntity box) {
                    Containers.dropContents(level, pos, box.getItems());
                }
                super.onRemove(state, level, pos, newState, movedByPiston);
            }
        }
    }

    public static final class SelfReviveInjectorItem extends Item {
        public SelfReviveInjectorItem(Properties properties) {
            super(properties);
        }

        @Override
        public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
            ItemStack stack = player.getItemInHand(hand);
            if (!level.isClientSide() && player instanceof ServerPlayer sp) {
                if (DownedAndRelicManager.didJustSelfReviveThisTick(sp)) {
                    return InteractionResultHolder.consume(stack);
                }
                boolean revived = DownedAndRelicManager.tryUseSelfReviveInjector(sp, stack);
                if (revived) {
                    return InteractionResultHolder.consume(stack);
                }
            }
            return InteractionResultHolder.pass(stack);
        }
    }

    public static final class BastionCoreBlock extends Block {
        public BastionCoreBlock(Properties properties) {
            super(properties);
        }

        @Override
        protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
            if (level.isClientSide()) {
                return InteractionResult.SUCCESS;
            }
            if (level instanceof ServerLevel sl && player instanceof ServerPlayer sp) {
                CoreCampaignManager.interactCoreBlock(sl, sp);
            }
            return InteractionResult.CONSUME;
        }

        @Override
        public boolean canEntityDestroy(BlockState state, BlockGetter level, BlockPos pos, Entity entity) {
            return false;
        }

        @Override
        public float getExplosionResistance(BlockState state, BlockGetter level, BlockPos pos, Explosion explosion) {
            return 3600000.0f;
        }
    }

    public static final class FoxholeRelicCrateBlock extends Block implements EntityBlock {
        public FoxholeRelicCrateBlock(Properties properties) {
            super(properties);
        }

        @Override
        public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
            return new FoxholeRelicCrateBlockEntity(pos, state);
        }

        @Override
        protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
            if (level.isClientSide()) {
                return InteractionResult.SUCCESS;
            }
            if (level instanceof ServerLevel sl && player instanceof ServerPlayer sp) {
                DownedAndRelicManager.interactRelicCrate(sl, pos, sp);
            }
            return InteractionResult.CONSUME;
        }

        @Override
        public boolean canEntityDestroy(BlockState state, BlockGetter level, BlockPos pos, Entity entity) {
            return false;
        }

        @Override
        public float getExplosionResistance(BlockState state, BlockGetter level, BlockPos pos, Explosion explosion) {
            return 3600000.0f;
        }
    }

    public static final class FoxholeRelicCrateBlockEntity extends BlockEntity {
        public static final int SLOT_COUNT = 54;
        private NonNullList<ItemStack> items = NonNullList.withSize(SLOT_COUNT, ItemStack.EMPTY);
        private UUID ownerUuid = null;
        private String ownerName = "";
        private int deathDay = 1;
        private UUID crateId = UUID.randomUUID();

        public FoxholeRelicCrateBlockEntity(BlockPos pos, BlockState state) {
            super(FOXHOLE_RELIC_CRATE_BE.get(), pos, state);
        }

        public void populate(UUID crateId, UUID ownerUuid, String ownerName, int deathDay, List<ItemStack> captured) {
            this.crateId = crateId != null ? crateId : UUID.randomUUID();
            this.ownerUuid = ownerUuid;
            this.ownerName = ownerName != null ? ownerName : "";
            this.deathDay = deathDay;
            this.items = NonNullList.withSize(SLOT_COUNT, ItemStack.EMPTY);
            int idx = 0;
            for (ItemStack st : captured) {
                if (st == null || st.isEmpty()) continue;
                if (idx < SLOT_COUNT) {
                    this.items.set(idx++, st.copy());
                }
            }
            setChanged();
        }

        public UUID getCrateId() {
            return crateId;
        }

        public UUID getOwnerUuid() {
            return ownerUuid;
        }

        public String getOwnerName() {
            return ownerName;
        }

        public int getDeathDay() {
            return deathDay;
        }

        public NonNullList<ItemStack> getItems() {
            return items;
        }

        public int countNonEmptySlots() {
            int c = 0;
            for (ItemStack st : items) {
                if (!st.isEmpty()) c++;
            }
            return c;
        }

        public boolean isEmpty() {
            return countNonEmptySlots() == 0;
        }

        public List<ItemStack> drainToPlayer(ServerPlayer player) {
            List<ItemStack> leftover = new ArrayList<>();
            for (int i = 0; i < items.size(); i++) {
                ItemStack st = items.get(i);
                if (st.isEmpty()) continue;
                ItemStack copy = st.copy();
                if (player.getInventory().add(copy)) {
                    if (copy.isEmpty()) {
                        items.set(i, ItemStack.EMPTY);
                    } else {
                        items.set(i, copy);
                        leftover.add(copy.copy());
                    }
                } else {
                    leftover.add(st.copy());
                }
            }
            setChanged();
            return leftover;
        }

        @Override
        protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
            super.saveAdditional(tag, registries);
            ContainerHelper.saveAllItems(tag, items, registries);
            if (crateId != null) tag.putUUID("CrateId", crateId);
            if (ownerUuid != null) tag.putUUID("OwnerUuid", ownerUuid);
            tag.putString("OwnerName", ownerName == null ? "" : ownerName);
            tag.putInt("DeathDay", deathDay);
        }

        @Override
        protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
            super.loadAdditional(tag, registries);
            items = NonNullList.withSize(SLOT_COUNT, ItemStack.EMPTY);
            ContainerHelper.loadAllItems(tag, items, registries);
            crateId = tag.hasUUID("CrateId") ? tag.getUUID("CrateId") : UUID.randomUUID();
            ownerUuid = tag.hasUUID("OwnerUuid") ? tag.getUUID("OwnerUuid") : null;
            ownerName = tag.getString("OwnerName");
            deathDay = tag.getInt("DeathDay");
        }
    }
}
