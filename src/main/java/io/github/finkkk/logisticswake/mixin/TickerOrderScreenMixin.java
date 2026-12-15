package io.github.finkkk.logisticswake.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.simibubi.create.content.logistics.stockTicker.StockKeeperRequestScreen;
import com.yision.phantom.content.logistics.tunablePortableTicker.TunablePortableTickerScreen;
import io.github.finkkk.logisticswake.WakeOrder;
import io.github.finkkk.logisticswake.WakeStatus;
import net.createmod.catnip.platform.services.NetworkHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.NetworkRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** 终端已就绪时把 Create 的下单包替换为带会话校验的远程下单包，其余情况保持原路径。 */
@Mixin(value = StockKeeperRequestScreen.class, remap = false)
abstract class TickerOrderScreenMixin {
    @WrapOperation(method = "sendIt", at = @At(value = "INVOKE",
        target = "Lnet/createmod/catnip/platform/services/NetworkHelper;sendToServer(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)V"))
    private void logisticswake$submit(NetworkHelper network, CustomPacketPayload payload, Operation<Void> original) {
        if ((Object) this instanceof TunablePortableTickerScreen screen && payload instanceof OrderPacketAccess request
            && !request.logisticswake$encodeRequester()) {
            var menu = screen.getMenu();
            var client = Minecraft.getInstance();
            var connection = client.getConnection();
            int state = WakeStatus.clientState(menu);
            if (state == WakeStatus.READY && connection != null && NetworkRegistry.hasChannel(connection, WakeOrder.TYPE.id())) {
                String address = request.logisticswake$address();
                if (address.length() > WakeOrder.MAX_ADDRESS_LENGTH) {
                    if (client.player != null) client.player.displayClientMessage(Component.literal("发货地址过长，本单未提交"), true);
                    return;
                }
                PacketDistributor.sendToServer(new WakeOrder(menu.sessionId, request.logisticswake$order(), address));
                return;
            }
        }
        original.call(network, payload);
    }
}
