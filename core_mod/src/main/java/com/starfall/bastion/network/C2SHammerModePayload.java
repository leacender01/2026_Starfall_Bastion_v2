package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Client-to-server request to cycle Builder/Repair Hammer mode, wall style, or clear line-build start anchor.
 * action: 0 = cycle mode (+1 / -1), 1 = cycle wall style, 2 = clear start pos
 */
public record C2SHammerModePayload(int action, int delta) implements CustomPacketPayload {
    public static final Type<C2SHammerModePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "c2s_hammer_mode")
    );

    public static final StreamCodec<ByteBuf, C2SHammerModePayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.VAR_INT,
            C2SHammerModePayload::action,
            ByteBufCodecs.VAR_INT,
            C2SHammerModePayload::delta,
            C2SHammerModePayload::new
    );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
