package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Server-to-client sync of nearby DamagedGhost & unfinished ProgressiveSite voxels for 3D translucent hologram rendering.
 */
public record S2CDamagedGhostsPayload(List<GhostVoxel> voxels) implements CustomPacketPayload {
    public record GhostVoxel(int x, int y, int z, String blockSpec, boolean progressive) {}

    public static final Type<S2CDamagedGhostsPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "s2c_damaged_ghosts")
    );

    public static final StreamCodec<ByteBuf, S2CDamagedGhostsPayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public S2CDamagedGhostsPayload decode(ByteBuf buf) {
            int n = Math.max(0, Math.min(512, buf.readInt()));
            List<GhostVoxel> list = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                int x = buf.readInt();
                int y = buf.readInt();
                int z = buf.readInt();
                String spec = ByteBufCodecs.STRING_UTF8.decode(buf);
                boolean prog = buf.readBoolean();
                list.add(new GhostVoxel(x, y, z, spec, prog));
            }
            return new S2CDamagedGhostsPayload(list);
        }

        @Override
        public void encode(ByteBuf buf, S2CDamagedGhostsPayload val) {
            List<GhostVoxel> list = val.voxels() == null ? List.of() : val.voxels();
            int n = Math.min(512, list.size());
            buf.writeInt(n);
            for (int i = 0; i < n; i++) {
                GhostVoxel v = list.get(i);
                buf.writeInt(v.x());
                buf.writeInt(v.y());
                buf.writeInt(v.z());
                ByteBufCodecs.STRING_UTF8.encode(buf, v.blockSpec() == null ? "minecraft:stone" : v.blockSpec());
                buf.writeBoolean(v.progressive());
            }
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
