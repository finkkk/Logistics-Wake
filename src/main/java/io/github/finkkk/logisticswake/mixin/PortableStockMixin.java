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

@Mixin(value = PortableTickerStockData.class, remap = false)
abstract class PortableStockMixin extends StockTickerBlockEntity {
    @Shadow @Final private Player player;

    protected PortableStockMixin(BlockEntityType<?> type, BlockPos pos, BlockState state) {
        super(type, pos, state);
    }

    @Override public InventorySummary getRecentSummary() {
        if (!(player instanceof ServerPlayer serverPlayer)) return super.getRecentSummary();
        if (behaviour == null) return new InventorySummary();
        if (LogisticsWake.usesNative(serverPlayer, behaviour.freqId)) return super.getRecentSummary();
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
