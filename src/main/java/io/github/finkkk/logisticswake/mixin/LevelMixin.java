package io.github.finkkk.logisticswake.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.finkkk.logisticswake.LogisticsWake;
import io.github.finkkk.logisticswake.WarehouseTickAccess;
import io.github.finkkk.logisticswake.WarehouseTickerIndex;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

@Mixin(Level.class)
abstract class LevelMixin implements WarehouseTickerIndex {
    @Unique private List<TickingBlockEntity> logisticswake$selectedTickers;

    @Override public void logisticswake$invalidateTickers() {
        logisticswake$selectedTickers = null;
    }

    @Inject(method = "addBlockEntityTicker", at = @At("TAIL"))
    private void logisticswake$onTickerAdded(TickingBlockEntity ticker, CallbackInfo ci) {
        if (logisticswake$selectedTickers != null
            && LogisticsWake.isWakingChunk(((Level) (Object) this).dimension(), ticker.getPos())) {
            logisticswake$invalidateTickers();
        }
    }

    @WrapOperation(method = "tickBlockEntities", at = @At(value = "INVOKE",
        target = "Ljava/util/List;iterator()Ljava/util/Iterator;"))
    private Iterator<TickingBlockEntity> logisticswake$selectTickers(List<TickingBlockEntity> all,
                                                                    Operation<Iterator<TickingBlockEntity>> original) {
        Level level = (Level) (Object) this;
        if (!(level instanceof WarehouseTickAccess access) || !access.logisticswake$onlyWarehouseTicks()) {
            logisticswake$invalidateTickers();
            return original.call(all);
        }
        // Keep vanilla initialization and ticker checks, but scan the dimension only when the selection changes.
        if (logisticswake$selectedTickers == null) {
            var selected = new ArrayList<TickingBlockEntity>();
            var tickers = original.call(all);
            while (tickers.hasNext()) {
                var ticker = tickers.next();
                if (ticker.isRemoved()) tickers.remove();
                else if (LogisticsWake.isWakingChunk(level.dimension(), ticker.getPos())) selected.add(ticker);
            }
            logisticswake$selectedTickers = selected;
        }
        return logisticswake$selectedTickers.iterator();
    }
}
