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
 * Server-to-client sync of 3D cargo crate visuals [0..4] on cargo truck / pickup beds.
 */
public record S2CVehicleCargoPayload(int vehicleEntityId, List<String> crateIds) implements CustomPacketPayload {
    public static final Type<S2CVehicleCargoPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(StarfallRegistry.MOD_ID, "s2c_vehicle_cargo")
    );

    public static final StreamCodec<ByteBuf, S2CVehicleCargoPayload> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public S2CVehicleCargoPayload decode(ByteBuf buf) {
            int vehId = buf.readInt();
            int n = Math.max(0, Math.min(8, buf.readInt()));
            List<String> list = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                list.add(ByteBufCodecs.STRING_UTF8.decode(buf));
            }
            return new S2CVehicleCargoPayload(vehId, List.copyOf(list));
        }

        @Override
        public void encode(ByteBuf buf, S2CVehicleCargoPayload val) {
            buf.writeInt(val.vehicleEntityId());
            List<String> list = val.crateIds() == null ? List.of() : val.crateIds();
            int n = Math.min(8, list.size());
            buf.writeInt(n);
            for (int i = 0; i < n; i++) {
                ByteBufCodecs.STRING_UTF8.encode(buf, list.get(i) == null ? "" : list.get(i));
            }
        }
    };

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
