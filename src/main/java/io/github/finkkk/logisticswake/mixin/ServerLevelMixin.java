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
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.storage.WritableLevelData;
import net.neoforged.neoforge.entity.PartEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 原版会在没有玩家的维度累计 emptyTime 后跳过实体与方块实体的 tick。
 * 本 mixin 只对这些维度里处于发货区域的实体和方块实体补 tick；只读查看票据不会触发这里。
 */
@Mixin(ServerLevel.class)
abstract class ServerLevelMixin extends Level implements WarehouseTickAccess {
    @Shadow private int emptyTime;
    @Shadow @Final EntityTickList entityTickList;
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
        // 原版在这个注入点之前已经递增 emptyTime，并据此决定是否跳过实体和方块实体 tick。
        if (emptyTime <= 300 || !LogisticsWake.hasWakingChunks(dimension())) return;

        ServerLevel level = (ServerLevel) (Object) this;
        entityTickList.forEach(entity -> {
            if (entity.isRemoved() || entity instanceof PartEntity<?> || tickRateManager().isEntityFrozen(entity)
                || !LogisticsWake.isWakingChunk(dimension(), entity.blockPosition())
                || !level.isPositionEntityTicking(entity.blockPosition())) return;
            entity.checkDespawn();
            var vehicle = entity.getVehicle();
            if (vehicle != null) {
                if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) return;
                entity.stopRiding();
            }
            if (!entity.isRemoved()) guardEntityTick(level::tickNonPassenger, entity);
        });

        logisticswake$tickingWarehouses = true;
        try {
            tickBlockEntities();
        } finally {
            logisticswake$tickingWarehouses = false;
        }
    }
}
