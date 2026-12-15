package io.github.finkkk.logisticswake;

/** 注入 Level 的方块实体 ticker 选择缓存；票据范围变化时让缓存失效。 */
public interface WarehouseTickerIndex {
    void logisticswake$invalidateTickers();
}
