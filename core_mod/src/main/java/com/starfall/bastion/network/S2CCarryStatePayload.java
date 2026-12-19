package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Server-to-client sync of two-arm physical crate carrying visuals for players & convoy loader NPCs.
 */
public record S2CCarryStatePayload(int carrierEntityId, String crateId, int tier) implements CustomPacketPayload {
    public static final Type<S2CCarryStatePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "s2c_carry_state")
    );

    public static final StreamCodec<ByteBuf, S2CCarryStatePayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public S2CCarryStatePayload decode(ByteBuf buf) {
            int entityId = buf.readInt();
            String crateId = ByteBufCodecs.STRING_UTF8.decode(buf);
            int tier = buf.readInt();
            return new S2CCarryStatePayload(entityId, crateId, tier);
        }

        @Override
        public void encode(ByteBuf buf, S2CCarryStatePayload val) {
            buf.writeInt(val.carrierEntityId());
            ByteBufCodecs.STRING_UTF8.encode(buf, val.crateId() == null ? "" : val.crateId());
            buf.writeInt(val.tier());
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
