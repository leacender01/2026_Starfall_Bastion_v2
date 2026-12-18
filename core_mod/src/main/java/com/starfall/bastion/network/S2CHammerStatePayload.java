package com.starfall.bastion.network;

import com.starfall.bastion.registry.StarfallRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/**
 * Server-to-client sync for Builder/Repair Hammer mode, wall/road styles, height mode,
 * 2-step line anchors, and 180m corridor telemetry.
 */
public record S2CHammerStatePayload(
        String modeId,
        String wallStyleId,
        String roadStyleId,
        int heightMode,
        int airDistance,
        boolean hasStartPos,
        int startX,
        int startY,
        int startZ,
        boolean hasEndPos,
        int endX,
        int endY,
        int endZ,
        boolean hasAnchors,
        boolean insideCorridor,
        double distanceToAnchor,
        double anchorX,
        double anchorZ,
        int corridorHalfWidth
) implements CustomPacketPayload {
    public static final Type<S2CHammerStatePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "s2c_hammer_state")
    );

    public static final StreamCodec<ByteBuf, S2CHammerStatePayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public S2CHammerStatePayload decode(ByteBuf buf) {
            String modeId = ByteBufCodecs.STRING_UTF8.decode(buf);
            String wallStyleId = ByteBufCodecs.STRING_UTF8.decode(buf);
            String roadStyleId = ByteBufCodecs.STRING_UTF8.decode(buf);
            int heightMode = buf.readInt();
            int airDistance = buf.readInt();
            boolean hasStart = buf.readBoolean();
            int sx = buf.readInt();
            int sy = buf.readInt();
            int sz = buf.readInt();
            boolean hasEnd = buf.readBoolean();
            int ex = buf.readInt();
            int ey = buf.readInt();
            int ez = buf.readInt();
            boolean hasAnchors = buf.readBoolean();
            boolean inside = buf.readBoolean();
            double dist = buf.readDouble();
            double ax = buf.readDouble();
            double az = buf.readDouble();
            int halfW = buf.readInt();
            return new S2CHammerStatePayload(
                    modeId, wallStyleId, roadStyleId, heightMode, airDistance,
                    hasStart, sx, sy, sz, hasEnd, ex, ey, ez,
                    hasAnchors, inside, dist, ax, az, halfW
            );
        }

        @Override
        public void encode(ByteBuf buf, S2CHammerStatePayload val) {
            ByteBufCodecs.STRING_UTF8.encode(buf, val.modeId() == null ? "repair_build" : val.modeId());
            ByteBufCodecs.STRING_UTF8.encode(buf, val.wallStyleId() == null ? "sandbag_wall" : val.wallStyleId());
            ByteBufCodecs.STRING_UTF8.encode(buf, val.roadStyleId() == null ? "asphalt_road_3w" : val.roadStyleId());
            buf.writeInt(val.heightMode());
            buf.writeInt(val.airDistance());
            buf.writeBoolean(val.hasStartPos());
            buf.writeInt(val.startX());
            buf.writeInt(val.startY());
            buf.writeInt(val.startZ());
            buf.writeBoolean(val.hasEndPos());
            buf.writeInt(val.endX());
            buf.writeInt(val.endY());
            buf.writeInt(val.endZ());
            buf.writeBoolean(val.hasAnchors());
            buf.writeBoolean(val.insideCorridor());
            buf.writeDouble(val.distanceToAnchor());
            buf.writeDouble(val.anchorX());
            buf.writeDouble(val.anchorZ());
            buf.writeInt(val.corridorHalfWidth());
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
