package com.starfall.bastion.construction;

import com.starfall.bastion.registry.StarfallRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Emplacement ammo supply box BlockEntity storing 8 real ammo slots + buy-button metadata.
 */
public final class AmmoSupplyCrateBlockEntity extends BlockEntity {
    public static final int SLOT_COUNT = 7;

    private NonNullList<ItemStack> items = NonNullList.withSize(SLOT_COUNT, ItemStack.EMPTY);
    private String linkedStructureId = "";
    private String buyApAmmoItemId = "superbwarfare:large_shell_ap";
    private String buyAmmoItemId = "superbwarfare:large_shell_he";
    private int buyAmmoCount = 4;
    private int buyCreditsCost = 30;

    public AmmoSupplyCrateBlockEntity(BlockPos pos, BlockState state) {
        super(StarfallRegistry.AMMO_SUPPLY_CRATE_BE.get(), pos, state);
    }

    public void configure(String structureId, String ammoItemId, int buyCount, int buyCredits) {
        this.linkedStructureId = structureId == null ? "" : structureId;
        if (ammoItemId != null && !ammoItemId.isBlank()) {
            this.buyAmmoItemId = ammoItemId;
        }
        if (buyCount > 0) {
            this.buyAmmoCount = buyCount;
        }
        this.buyCreditsCost = Math.max(0, buyCredits);
        setChanged();
    }

    public NonNullList<ItemStack> getItems() {
        return items;
    }

    public String getLinkedStructureId() {
        return linkedStructureId;
    }

    public String getBuyApAmmoItemId() {
        return buyApAmmoItemId;
    }

    public String getBuyAmmoItemId() {
        return buyAmmoItemId;
    }

    public int getBuyAmmoCount() {
        return buyAmmoCount;
    }

    public int getBuyCreditsCost() {
        return buyCreditsCost;
    }

    /**
     * Inserts into slots 0..7; returns leftover count that did not fit.
     */
    public int insertAmmo(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return 0;
        int rem = stack.getCount();
        int maxStack = Math.min(stack.getMaxStackSize(), 64);

        for (int i = 0; i < SLOT_COUNT && rem > 0; i++) {
            ItemStack cur = items.get(i);
            if (!cur.isEmpty() && ItemStack.isSameItemSameComponents(cur, stack) && cur.getCount() < maxStack) {
                int add = Math.min(rem, maxStack - cur.getCount());
                ItemStack next = cur.copy();
                next.grow(add);
                items.set(i, next);
                rem -= add;
            }
        }
        for (int i = 0; i < SLOT_COUNT && rem > 0; i++) {
            ItemStack cur = items.get(i);
            if (cur.isEmpty()) {
                int put = Math.min(rem, maxStack);
                ItemStack placed = stack.copy();
                placed.setCount(put);
                items.set(i, placed);
                rem -= put;
            }
        }
        if (rem != stack.getCount()) {
            setChanged();
        }
        return rem;
    }

    public int countItem(String itemId) {
        if (itemId == null || itemId.isBlank()) return 0;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item target = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (target == Items.AIR) return 0;
        int total = 0;
        for (ItemStack st : items) {
            if (!st.isEmpty() && st.is(target)) {
                total += st.getCount();
            }
        }
        return total;
    }

    public int drainItem(String itemId, int needed) {
        if (needed <= 0 || itemId == null || itemId.isBlank()) return 0;
        ResourceLocation rl = ResourceLocation.tryParse(itemId);
        Item target = rl != null ? BuiltInRegistries.ITEM.get(rl) : Items.AIR;
        if (target == Items.AIR) return 0;
        int drained = 0;
        for (int i = 0; i < SLOT_COUNT && drained < needed; i++) {
            ItemStack cur = items.get(i);
            if (!cur.isEmpty() && cur.is(target)) {
                int take = Math.min(needed - drained, cur.getCount());
                ItemStack next = cur.copy();
                next.shrink(take);
                items.set(i, next.isEmpty() ? ItemStack.EMPTY : next);
                drained += take;
            }
        }
        if (drained > 0) {
            setChanged();
        }
        return drained;
    }

    public void drainAllToPlayer(ServerPlayer player) {
        if (player == null) return;
        boolean changed = false;
        for (int i = 0; i < SLOT_COUNT; i++) {
            ItemStack st = items.get(i);
            if (st.isEmpty()) continue;
            ItemStack copy = st.copy();
            if (!player.getInventory().add(copy) && !copy.isEmpty()) {
                player.drop(copy, false);
            }
            items.set(i, ItemStack.EMPTY);
            changed = true;
        }
        if (changed) {
            player.getInventory().setChanged();
            setChanged();
        }
    }

    public void clearAllItems() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            items.set(i, ItemStack.EMPTY);
        }
        setChanged();
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        ContainerHelper.saveAllItems(tag, items, registries);
        tag.putString("LinkedStructureId", linkedStructureId == null ? "" : linkedStructureId);
        tag.putString("BuyApAmmoItemId", buyApAmmoItemId == null ? "" : buyApAmmoItemId);
        tag.putString("BuyAmmoItemId", buyAmmoItemId == null ? "" : buyAmmoItemId);
        tag.putInt("BuyAmmoCount", buyAmmoCount);
        tag.putInt("BuyCreditsCost", buyCreditsCost);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        items = NonNullList.withSize(SLOT_COUNT, ItemStack.EMPTY);
        ContainerHelper.loadAllItems(tag, items, registries);
        linkedStructureId = tag.getString("LinkedStructureId");
        String loadedAp = tag.getString("BuyApAmmoItemId");
        buyApAmmoItemId = loadedAp.isBlank() ? "superbwarfare:large_shell_ap" : loadedAp;
        String loadedAmmo = tag.getString("BuyAmmoItemId");
        buyAmmoItemId = loadedAmmo.isBlank() ? "superbwarfare:large_shell_he" : loadedAmmo;
        buyAmmoCount = tag.contains("BuyAmmoCount") ? Math.max(1, tag.getInt("BuyAmmoCount")) : 4;
        buyCreditsCost = tag.contains("BuyCreditsCost") ? Math.max(0, tag.getInt("BuyCreditsCost")) : 30;
    }
}
