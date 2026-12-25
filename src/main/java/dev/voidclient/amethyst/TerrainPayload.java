package dev.voidclient.amethyst;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** One message about distant terrain, either way; {@link TerrainWire} says what is in it. */
public record TerrainPayload(byte[] data) implements CustomPacketPayload {
    private static final int LARGEST = 1 << 20;
    public static final Type<TerrainPayload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("amethyst", "terrain"));
    private static final StreamCodec<FriendlyByteBuf, TerrainPayload> CODEC = StreamCodec.of(
        (buffer, payload) -> buffer.writeBytes(payload.data), buffer -> {
            int length = buffer.readableBytes();
            if (length > LARGEST) throw new IllegalArgumentException("Distant terrain message of " + length + " bytes");
            var data = new byte[length];
            buffer.readBytes(data);
            return new TerrainPayload(data);
        });

    @Override
    public Type<TerrainPayload> type() {
        return TYPE;
    }

    /** The messages the game knows and this one, which it would discard otherwise. */
    public static List<?> with(List<?> known) {
        var all = new ArrayList<Object>(known);
        all.add(new TypeAndCodec<>(TYPE, CODEC));
        return all;
    }
}
