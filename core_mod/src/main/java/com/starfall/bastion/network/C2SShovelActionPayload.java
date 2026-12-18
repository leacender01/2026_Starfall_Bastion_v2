package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Client-to-server control packet for the multi-node Tactical Sapper Shovel.
 * action: 0=width delta, 1=depth delta, 2=cycle mode, 3=undo last node, 4=clear nodes, 5=confirm trench
 */
public record C2SShovelActionPayload(int action, int delta) implements CustomPacketPayload {
    public static final Type<C2SShovelActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "c2s_shovel_action")
    );

    public static final StreamCodec<ByteBuf, C2SShovelActionPayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT,
            C2SShovelActionPayload::action,
            ByteBufCodecs.VAR_INT,
            C2SShovelActionPayload::delta,
            C2SShovelActionPayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
