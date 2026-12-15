package io.github.finkkk.logisticswake;

import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.content.logistics.tunablePortableTicker.TunablePortableTickerItem;
import com.yision.phantom.content.logistics.tunablePortableTicker.TunablePortableTickerMenu;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

/** 客户端到服务端的远程下单包，带上终端会话防止旧界面误提交到新频道。 */
public record WakeOrder(UUID session, PackageOrderWithCrafts order, String address) implements CustomPacketPayload {
    public static final int MAX_ADDRESS_LENGTH = 64;
    public static final Type<WakeOrder> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("logisticswake", "wake_order"));
    // 网络层放宽到 128 个字符，超长地址留给 submit 正常提示，而不是直接让包解码失败。
    static final StreamCodec<RegistryFriendlyByteBuf, WakeOrder> CODEC = StreamCodec.composite(
        UUIDUtil.STREAM_CODEC, WakeOrder::session, PackageOrderWithCrafts.STREAM_CODEC, WakeOrder::order,
        ByteBufCodecs.stringUtf8(128), WakeOrder::address, WakeOrder::new);

    @Override public Type<WakeOrder> type() { return TYPE; }

    void submit(ServerPlayer player) {
        if (!(player.containerMenu instanceof TunablePortableTickerMenu menu)
            || !menu.sessionId.equals(session) || !menu.stillValid(player)) {
            player.sendSystemMessage(LogisticsWake.wakeMessage("终端已切换或关闭，本单未提交"));
            return;
        }
        if (order.isEmpty()) return;
        if (address.length() > MAX_ADDRESS_LENGTH) {
            player.sendSystemMessage(LogisticsWake.wakeMessage("发货地址最长 64 个字符，本单未提交"));
            return;
        }
        if (LogisticsWake.order(player, menu.sessionNetwork, order, address))
            TunablePortableTickerItem.saveAddress(menu.locator.resolve(player), menu.sessionNetwork, address.strip());
    }
}
