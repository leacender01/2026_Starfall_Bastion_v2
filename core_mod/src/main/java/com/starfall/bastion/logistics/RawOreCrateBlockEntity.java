package com.starfall.bastion.logistics;

import com.starfall.bastion.config.StarfallConfig;
import com.starfall.bastion.registry.StarfallRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * BlockEntity storing raw ore crate purity tier (1..5), refined alloy yield, and source outpost ID.
 */
public final class RawOreCrateBlockEntity extends BlockEntity {
    public static final String TAG_TIER = "starfall_ore_tier";
    public static final String TAG_YIELD = "starfall_ore_yield";
    public static final String TAG_OUTPOST = "starfall_source_outpost";

    private int oreTier = 1;
    private int alloyYield = 4;
    private String sourceOutpostId = "";

    public RawOreCrateBlockEntity(BlockPos pos, BlockState state) {
        super(StarfallRegistry.RAW_ORE_CRATE_BE.get(), pos, state);
    }

    public void configure(int tier, int yield, String outpostId) {
        this.oreTier = Math.max(1, Math.min(5, tier));
        this.alloyYield = yield > 0 ? yield : StarfallConfig.get().logistics().alloyYieldForTier(this.oreTier);
        this.sourceOutpostId = outpostId == null ? "" : outpostId;
        setChanged();
        if (level != null && !level.isClientSide()) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), 3);
        }
    }

    public int getOreTier() {
        return Math.max(1, Math.min(5, oreTier));
    }

    public int getAlloyYield() {
        return alloyYield > 0 ? alloyYield : StarfallConfig.get().logistics().alloyYieldForTier(getOreTier());
    }

    public String getSourceOutpostId() {
        return sourceOutpostId == null ? "" : sourceOutpostId;
    }

    public ItemStack toItemStack() {
        ItemStack stack = new ItemStack(StarfallRegistry.RAW_ORE_CRATE.get());
        CompoundTag tag = new CompoundTag();
        tag.putInt(TAG_TIER, getOreTier());
        tag.putInt(TAG_YIELD, getAlloyYield());
        if (sourceOutpostId != null && !sourceOutpostId.isBlank()) {
            tag.putString(TAG_OUTPOST, sourceOutpostId);
        }
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
        return stack;
    }

    public void applyFromItemStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return;
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return;
        CompoundTag t = cd.copyTag();
        int tier = t.contains(TAG_TIER) ? Math.max(1, Math.min(5, t.getInt(TAG_TIER))) : 1;
        int yield = t.contains(TAG_YIELD) && t.getInt(TAG_YIELD) > 0
                ? t.getInt(TAG_YIELD)
                : StarfallConfig.get().logistics().alloyYieldForTier(tier);
        String src = t.getString(TAG_OUTPOST);
        configure(tier, yield, src);
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        tag.putInt(TAG_TIER, getOreTier());
        tag.putInt(TAG_YIELD, getAlloyYield());
        tag.putString(TAG_OUTPOST, sourceOutpostId == null ? "" : sourceOutpostId);
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        this.oreTier = tag.contains(TAG_TIER) ? Math.max(1, Math.min(5, tag.getInt(TAG_TIER))) : 1;
        this.alloyYield = tag.contains(TAG_YIELD) && tag.getInt(TAG_YIELD) > 0
                ? tag.getInt(TAG_YIELD)
                : StarfallConfig.get().logistics().alloyYieldForTier(this.oreTier);
        this.sourceOutpostId = tag.getString(TAG_OUTPOST);
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = super.getUpdateTag(registries);
        saveAdditional(tag, registries);
        return tag;
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
