package cn.zenoxs.yuisync.mod;

import cn.zenoxs.yuisync.core.bridge.ServerBridgeProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * {@code yuisync:bridge} 的双向 payload：只承载原始 UTF-8 JSON 字节（无长度前缀、不用 writeUtf / readUtf）。
 * 解析与校验全部在 {@link ServerBridgeProtocol} 中完成。
 */
record BridgePacket(byte[] data) implements CustomPacketPayload {
    static final Type<BridgePacket> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath(ServerBridgeProtocol.NAMESPACE, ServerBridgeProtocol.PATH));
    private static final byte[] EMPTY = new byte[0];

    /** 编码只写 JSON 字节；解码读取全部剩余字节，超过 16 KiB 直接跳过并返回空帧（随后被安全忽略）。 */
    static final StreamCodec<FriendlyByteBuf, BridgePacket> CODEC = StreamCodec.of(
            (buf, p) -> buf.writeBytes(p.data()),
            buf -> {
                int len = buf.readableBytes();
                if (len > ServerBridgeProtocol.MAX_FRAME_BYTES) {
                    buf.skipBytes(len);
                    return new BridgePacket(EMPTY);
                }
                byte[] b = new byte[len];
                buf.readBytes(b);
                return new BridgePacket(b);
            });

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
