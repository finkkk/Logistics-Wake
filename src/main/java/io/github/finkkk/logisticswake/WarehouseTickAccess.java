package io.github.finkkk.logisticswake;

import net.minecraft.core.BlockPos;

public interface WarehouseTickAccess {
    boolean logisticswake$isDimensionIdle();
    boolean logisticswake$allowsBlockTick(BlockPos position);
}
