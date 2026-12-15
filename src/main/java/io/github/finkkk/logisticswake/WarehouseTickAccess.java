package io.github.finkkk.logisticswake;

/** 注入 ServerLevel 的只读状态，供空维度补 tick 的路径判断当前模式和维度是否空闲。 */
public interface WarehouseTickAccess {
    boolean logisticswake$isDimensionIdle();
    boolean logisticswake$onlyWarehouseTicks();
}
