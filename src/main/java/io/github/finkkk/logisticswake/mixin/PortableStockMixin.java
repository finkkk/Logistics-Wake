package io.github.finkkk.logisticswake.mixin;

import com.simibubi.create.content.logistics.packager.*;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour.RequestType;
import com.simibubi.create.content.logistics.stockTicker.*;
import com.yision.phantom.content.logistics.tunablePortableTicker.PortableTickerStockData;
import io.github.finkkk.logisticswake.LogisticsWake;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.*;

/**
 * 让便携终端在「原版可运行」和「物流唤醒托管」两种库存来源之间切换。
 * 原版可运行时完全交回幻翼和机械动力，只在远程仓库已就绪时读取物流唤醒的只读快照。
 */
@Mixin(value = PortableTickerStockData.class, remap = false)
abstract class PortableStockMixin extends StockTickerBlockEntity {
    @Shadow @Final private Player player;

    protected PortableStockMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Override public InventorySummary getRecentSummary() {
        if (!(player instanceof ServerPlayer serverPlayer)) return super.getRecentSummary();
        if (behaviour == null) return new InventorySummary();
        boolean local = LogisticsWake.usesNative(serverPlayer, behaviour.freqId);
        // 库存刷新时顺带推送按钮状态：仓库后台加载完成后，打开着的终端下一轮刷新就能切到 READY。
        LogisticsWake.sendTerminalStatus(serverPlayer, behaviour.freqId, local);
        if (local) return super.getRecentSummary();
        var stock = LogisticsWake.stock(serverPlayer, behaviour.freqId);
        activeLinks = stock.contributingLinks;
        return stock;
    }

    @Override public InventorySummary getAccurateSummary() {
        if (!(player instanceof ServerPlayer serverPlayer)) return super.getAccurateSummary();
        if (behaviour == null) return new InventorySummary();
        if (LogisticsWake.usesNative(serverPlayer, behaviour.freqId)) return super.getAccurateSummary();
        return LogisticsWake.accurateStock(serverPlayer, behaviour.freqId);
    }

    @Override public boolean broadcastPackageRequest(RequestType type, PackageOrderWithCrafts order,
                                                      IdentifiedInventory ignored, String address) {
        if (!(player instanceof ServerPlayer serverPlayer)) return super.broadcastPackageRequest(type, order, ignored, address);
        if (behaviour == null) return false;
        if (LogisticsWake.usesNative(serverPlayer, behaviour.freqId))
            return super.broadcastPackageRequest(type, order, ignored, address);
        if (order.isEmpty()) return false;
        boolean sent = LogisticsWake.order(serverPlayer, behaviour.freqId, order, address);
        if (sent) previouslyUsedAddress = address;
        return sent;
    }
}
