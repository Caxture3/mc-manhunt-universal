package com.caxture.manhuntuniversal.fabric.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Optional one-way channel independent of the tracking handshake. */
public record RecoveryCameraPayload(boolean locked) implements CustomPacketPayload {
    public static final Type<RecoveryCameraPayload> TYPE = new Type<>(Identifier.parse("randomanhunt:recovery_camera"));
    public static final StreamCodec<RegistryFriendlyByteBuf, RecoveryCameraPayload> CODEC = StreamCodec.of(
            (buffer, payload) -> buffer.writeBoolean(payload.locked),
            buffer -> new RecoveryCameraPayload(buffer.readByte() == 1));

    @Override
    public Type<RecoveryCameraPayload> type() {
        return TYPE;
    }
}
