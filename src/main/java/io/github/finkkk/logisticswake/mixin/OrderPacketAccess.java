package io.github.finkkk.logisticswake.mixin;

import com.simibubi.create.content.logistics.stockTicker.PackageOrderRequestPacket;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取 Create 原版下单包里的字段，供客户端决定是否替换为远程下单包。 */
@Mixin(value = PackageOrderRequestPacket.class, remap = false)
interface OrderPacketAccess {
    @Accessor("order") PackageOrderWithCrafts logisticswake$order();
    @Accessor("address") String logisticswake$address();
    @Accessor("encodeRequester") boolean logisticswake$encodeRequester();
}
