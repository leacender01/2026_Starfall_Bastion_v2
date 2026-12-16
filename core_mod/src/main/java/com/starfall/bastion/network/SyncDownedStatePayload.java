package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Syncs currently downed player UUIDs to clients so PlayerPoseMixin can enforce prone pose smoothly.
 */
public record SyncDownedStatePayload(List<String> downedUuids) implements CustomPacketPayload {
    public static final Type<SyncDownedStatePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "sync_downed_state")
    );

    public static final StreamCodec<ByteBuf, SyncDownedStatePayload> STREAM_CODEC = StreamCodec.composite(
            ByteBufCodecs.STRING_UTF8.apply(ByteBufCodecs.list()),
            SyncDownedStatePayload::downedUuids,
            SyncDownedStatePayload::new
    );

    public static SyncDownedStatePayload fromUuids(Iterable<UUID> uuids) {
        List<String> out = new ArrayList<>();
        for (UUID u : uuids) {
            if (u != null) out.add(u.toString());
        }
        return new SyncDownedStatePayload(out);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
