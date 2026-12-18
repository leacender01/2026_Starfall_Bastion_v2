package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

/**
 * Server-to-client sync for multi-node Tactical Sapper Shovel settings, node polyline,
 * and remaining blocks in the player's active progressive trench excavation job.
 */
public record S2CShovelStatePayload(
        int mode,
        int width,
        int depth,
        List<int[]> nodes,
        List<int[]> activeRemaining
) implements CustomPacketPayload {
    public static final Type<S2CShovelStatePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "s2c_shovel_state")
    );

    public static final StreamCodec<ByteBuf, S2CShovelStatePayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public S2CShovelStatePayload decode(ByteBuf buf) {
            int mode = buf.readInt();
            int width = buf.readInt();
            int depth = buf.readInt();
            int nNodes = Math.max(0, Math.min(64, buf.readInt()));
            List<int[]> nodes = new ArrayList<>(nNodes);
            for (int i = 0; i < nNodes; i++) {
                nodes.add(new int[]{buf.readInt(), buf.readInt(), buf.readInt()});
            }
            int nRem = Math.max(0, Math.min(512, buf.readInt()));
            List<int[]> rem = new ArrayList<>(nRem);
            for (int i = 0; i < nRem; i++) {
                rem.add(new int[]{buf.readInt(), buf.readInt(), buf.readInt()});
            }
            return new S2CShovelStatePayload(mode, width, depth, List.copyOf(nodes), List.copyOf(rem));
        }

        @Override
        public void encode(ByteBuf buf, S2CShovelStatePayload val) {
            buf.writeInt(val.mode());
            buf.writeInt(val.width());
            buf.writeInt(val.depth());
            List<int[]> nodes = val.nodes() == null ? List.of() : val.nodes();
            int nCount = Math.min(64, nodes.size());
            buf.writeInt(nCount);
            for (int i = 0; i < nCount; i++) {
                int[] p = nodes.get(i);
                buf.writeInt(p[0]);
                buf.writeInt(p[1]);
                buf.writeInt(p[2]);
            }
            List<int[]> rem = val.activeRemaining() == null ? List.of() : val.activeRemaining();
            int rCount = Math.min(512, rem.size());
            buf.writeInt(rCount);
            for (int i = 0; i < rCount; i++) {
                int[] p = rem.get(i);
                buf.writeInt(p[0]);
                buf.writeInt(p[1]);
                buf.writeInt(p[2]);
            }
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
