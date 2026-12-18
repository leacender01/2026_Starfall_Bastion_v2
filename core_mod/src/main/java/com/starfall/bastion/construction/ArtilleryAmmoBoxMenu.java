package com.starfall.bastion.construction;

import com.starfall.bastion.state.CampaignSavedData;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;

/**
 * 1x9 ChestMenu for emplacement ammo boxes:
 * - Slots 0..6 store physical ammo stacks inside AmmoSupplyCrateBlockEntity
 * - Slot 7 is a locked virtual buy button for +4 AP shells (30 credits)
 * - Slot 8 is a locked virtual buy button for +4 HE shells (30 credits)
 */
public final class ArtilleryAmmoBoxMenu extends ChestMenu {
    public static final int BUY_AP_SLOT_INDEX = 7;
    public static final int BUY_HE_SLOT_INDEX = 8;
    public static final int BUY_SLOT_INDEX = BUY_HE_SLOT_INDEX;

    private final AmmoSupplyCrateBlockEntity box;

    private static final class BoxContainerAdapter implements Container {
        private final AmmoSupplyCrateBlockEntity box;

        BoxContainerAdapter(AmmoSupplyCrateBlockEntity box) {
            this.box = box;
        }

        @Override
        public int getContainerSize() {
            return 9;
        }

        @Override
        public boolean isEmpty() {
            for (ItemStack st : box.getItems()) {
                if (!st.isEmpty()) return false;
            }
            return false;
        }

        @Override
        public ItemStack getItem(int index) {
            if (index == BUY_AP_SLOT_INDEX) {
                return buildBuyButtonStack(box.getBuyApAmmoItemId(), "AP 穿甲彈", box.getBuyAmmoCount(), box.getBuyCreditsCost());
            }
            if (index == BUY_HE_SLOT_INDEX) {
                return buildBuyButtonStack(box.getBuyAmmoItemId(), "HE 高爆彈", box.getBuyAmmoCount(), box.getBuyCreditsCost());
            }
            if (index >= 0 && index < AmmoSupplyCrateBlockEntity.SLOT_COUNT) {
                return box.getItems().get(index);
            }
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack removeItem(int index, int count) {
            if (index < 0 || index >= AmmoSupplyCrateBlockEntity.SLOT_COUNT) {
                return ItemStack.EMPTY;
            }
            ItemStack cur = box.getItems().get(index);
            if (cur.isEmpty() || count <= 0) return ItemStack.EMPTY;
            ItemStack split = cur.split(count);
            if (cur.isEmpty()) {
                box.getItems().set(index, ItemStack.EMPTY);
            }
            box.setChanged();
            return split;
        }

        @Override
        public ItemStack removeItemNoUpdate(int index) {
            if (index < 0 || index >= AmmoSupplyCrateBlockEntity.SLOT_COUNT) {
                return ItemStack.EMPTY;
            }
            ItemStack cur = box.getItems().get(index);
            if (cur.isEmpty()) return ItemStack.EMPTY;
            box.getItems().set(index, ItemStack.EMPTY);
            return cur;
        }

        @Override
        public void setItem(int index, ItemStack stack) {
            if (index < 0 || index >= AmmoSupplyCrateBlockEntity.SLOT_COUNT) {
                return;
            }
            box.getItems().set(index, stack == null ? ItemStack.EMPTY : stack);
            box.setChanged();
        }

        @Override
        public void setChanged() {
            box.setChanged();
        }

        @Override
        public boolean stillValid(Player player) {
            if (box.isRemoved()) return false;
            return player.distanceToSqr(
                    box.getBlockPos().getX() + 0.5,
                    box.getBlockPos().getY() + 0.5,
                    box.getBlockPos().getZ() + 0.5
            ) <= 64.0;
        }

        @Override
        public void clearContent() {
            box.clearAllItems();
        }
    }

    private static final class LockedBuySlot extends Slot {
        LockedBuySlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }
    }

    public ArtilleryAmmoBoxMenu(int containerId, Inventory playerInventory, AmmoSupplyCrateBlockEntity box) {
        super(MenuType.GENERIC_9x1, containerId, playerInventory, new BoxContainerAdapter(box), 1);
        this.box = box;
        Slot oldAp = this.slots.get(BUY_AP_SLOT_INDEX);
        this.slots.set(BUY_AP_SLOT_INDEX, new LockedBuySlot(getContainer(), BUY_AP_SLOT_INDEX, oldAp.x, oldAp.y));
        Slot oldHe = this.slots.get(BUY_HE_SLOT_INDEX);
        this.slots.set(BUY_HE_SLOT_INDEX, new LockedBuySlot(getContainer(), BUY_HE_SLOT_INDEX, oldHe.x, oldHe.y));
    }

    public static ItemStack buildBuyButtonStack(AmmoSupplyCrateBlockEntity box) {
        return buildBuyButtonStack(box.getBuyAmmoItemId(), "HE 高爆彈", box.getBuyAmmoCount(), box.getBuyCreditsCost());
    }

    public static ItemStack buildBuyButtonStack(String ammoItemId, String label, int buyCount, int buyCost) {
        ResourceLocation rl = ResourceLocation.tryParse(ammoItemId);
        Item iconItem = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (iconItem == Items.AIR) {
            iconItem = Items.EMERALD;
        }
        ItemStack btn = new ItemStack(iconItem, Math.max(1, Math.min(64, buyCount)));
        btn.set(DataComponents.CUSTOM_NAME, Component.literal(String.format(
                "§a§l[購買 %s] §e+%d 發 §7(%d 信用幣)",
                label, buyCount, buyCost
        )));
        CustomData.update(DataComponents.CUSTOM_DATA, btn, tag -> tag.putBoolean("starfall_ammo_buy_btn", true));
        return btn;
    }

    @Override
    public void clicked(int slotId, int button, ClickType clickType, Player player) {
        if (slotId == BUY_AP_SLOT_INDEX || slotId == BUY_HE_SLOT_INDEX) {
            if (!player.level().isClientSide() && player instanceof ServerPlayer sp
                    && (clickType == ClickType.PICKUP || clickType == ClickType.QUICK_MOVE)) {
                String ammoId = slotId == BUY_AP_SLOT_INDEX ? box.getBuyApAmmoItemId() : box.getBuyAmmoItemId();
                String label = slotId == BUY_AP_SLOT_INDEX ? "AP 穿甲彈" : "HE 高爆彈";
                purchaseAmmo(sp, ammoId, label);
            }
            broadcastChanges();
            return;
        }
        super.clicked(slotId, button, clickType, player);
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (index == BUY_AP_SLOT_INDEX || index == BUY_HE_SLOT_INDEX) {
            return ItemStack.EMPTY;
        }
        Slot slot = (index >= 0 && index < this.slots.size()) ? this.slots.get(index) : null;
        if (slot == null || !slot.hasItem()) {
            return ItemStack.EMPTY;
        }
        ItemStack raw = slot.getItem();
        ItemStack ret = raw.copy();
        if (index < AmmoSupplyCrateBlockEntity.SLOT_COUNT) {
            if (!this.moveItemStackTo(raw, 9, this.slots.size(), true)) {
                return ItemStack.EMPTY;
            }
        } else {
            if (!this.moveItemStackTo(raw, 0, AmmoSupplyCrateBlockEntity.SLOT_COUNT, false)) {
                return ItemStack.EMPTY;
            }
        }
        if (raw.isEmpty()) {
            slot.setByPlayer(ItemStack.EMPTY);
        } else {
            slot.setChanged();
        }
        return ret;
    }

    @Override
    public boolean stillValid(Player player) {
        return getContainer().stillValid(player);
    }

    private void purchaseAmmo(ServerPlayer sp, String ammoItemId, String label) {
        if (!(sp.level() instanceof ServerLevel sl)) return;
        ServerLevel ow = sl.getServer().overworld();
        ResourceLocation rl = ResourceLocation.tryParse(ammoItemId);
        Item ammoItem = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (ammoItem == Items.AIR) {
            sp.displayClientMessage(Component.literal("§c[彈藥補購] §f彈藥設定無效：" + ammoItemId), true);
            return;
        }
        int qty = Math.max(1, box.getBuyAmmoCount());
        int cost = Math.max(0, box.getBuyCreditsCost());
        CampaignSavedData data = CampaignSavedData.get(ow);
        ConstructionLedgerLogic.CreditSplitPlan creditPlan = null;
        if (!sp.isCreative() && cost > 0) {
            creditPlan = ConstructionLedgerLogic.executeCreditSplitDetailed(data.getLedger(), sp.getUUID(), cost);
            if (creditPlan == null) {
                sp.displayClientMessage(Component.literal("§c[彈藥補購] §f信用幣不足（需 " + cost + " 信用幣）。"), true);
                return;
            }
        }

        int leftover = box.insertAmmo(new ItemStack(ammoItem, qty));
        if (leftover > 0) {
            ItemStack overflow = new ItemStack(ammoItem, leftover);
            if (!sp.getInventory().add(overflow)) {
                int undelivered = overflow.getCount();
                int actuallyDelivered = qty - undelivered;
                if (actuallyDelivered <= 0) {
                    ConstructionLedgerLogic.rollbackCreditSplit(data.getLedger(), sp.getUUID(), creditPlan);
                    sp.displayClientMessage(Component.literal("§c[彈藥補購] §f彈藥箱與背包皆已滿，已退還信用幣。"), true);
                    return;
                }
            }
        }
        data.setDirty();
        ow.playSound(null, box.getBlockPos(), SoundEvents.ARMOR_EQUIP_IRON.value(), SoundSource.BLOCKS, 0.85f, 1.25f);
        sp.displayClientMessage(Component.literal(String.format(
                "§a[彈藥補購] §f已消耗 %d 信用幣購買 +%d 發 %s！",
                (sp.isCreative() ? 0 : cost), qty, label
        )), true);
    }
}
