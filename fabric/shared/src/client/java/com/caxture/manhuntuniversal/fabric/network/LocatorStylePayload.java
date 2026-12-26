package com.caxture.manhuntuniversal.fabric.network;

import com.caxture.manhuntuniversal.protocol.LocatorBarStyle;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public record LocatorStylePayload(LocatorBarStyle style) implements CustomPacketPayload {
    public static final Type<LocatorStylePayload> TYPE = new Type<>(Identifier.parse(LocatorBarStyle.CHANNEL));
    public static final StreamCodec<RegistryFriendlyByteBuf, LocatorStylePayload> CODEC = StreamCodec.of(
            (buffer, payload) -> buffer.writeByte(payload.style.code()),
            buffer -> new LocatorStylePayload(LocatorBarStyle.decode(buffer.readByte())));

    @Override
    public Type<LocatorStylePayload> type() {
        return TYPE;
    }
}
