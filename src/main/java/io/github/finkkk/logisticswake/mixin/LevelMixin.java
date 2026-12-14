package io.github.finkkk.logisticswake.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import io.github.finkkk.logisticswake.WarehouseTickAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Level.class)
abstract class LevelMixin {
    @WrapOperation(method = "tickBlockEntities", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;shouldTickBlocksAt(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean logisticswake$limitBlockTicks(Level level, BlockPos position, Operation<Boolean> original) {
        if (level instanceof WarehouseTickAccess access && !access.logisticswake$allowsBlockTick(position)) return false;
        return original.call(level, position);
    }
}
