package io.github.finkkk.logisticswake.mixin;

import io.github.finkkk.logisticswake.LogisticsWake;
import io.github.finkkk.logisticswake.WarehouseTickAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

@Mixin(ServerLevel.class)
abstract class ServerLevelMixin extends Level implements WarehouseTickAccess {
    @Shadow private int emptyTime;
    @Unique private boolean logisticswake$tickingWarehouses;

    protected ServerLevelMixin(WritableLevelData data, ResourceKey<Level> dimension, RegistryAccess registries,
                               Holder<DimensionType> type, Supplier<ProfilerFiller> profiler,
                               boolean client, boolean debug, long seed, int neighborUpdateLimit) {
        super(data, dimension, registries, type, profiler, client, debug, seed, neighborUpdateLimit);
    }

    @Override public boolean logisticswake$isDimensionIdle() {
        return emptyTime >= 300;
    }

    @Override public boolean logisticswake$onlyWarehouseTicks() {
        return logisticswake$tickingWarehouses;
    }

    @Inject(method = "tick", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/entity/PersistentEntitySectionManager;tick()V"))
    private void logisticswake$tickWarehousesInEmptyDimension(BooleanSupplier hasTime, CallbackInfo ci) {
        // Vanilla increments emptyTime before deciding whether to skip entity and block entity ticks.
        if (!LogisticsWake.hasWakingChunks(dimension())) return;
        boolean dimensionIdle = emptyTime > 300;
        if (dimensionIdle) {
            logisticswake$tickingWarehouses = true;
            try {
                tickBlockEntities();
            } finally {
                logisticswake$tickingWarehouses = false;
            }
        }
        LogisticsWake.tickCourierDrops((ServerLevel) (Object) this, dimensionIdle);
    }
}
