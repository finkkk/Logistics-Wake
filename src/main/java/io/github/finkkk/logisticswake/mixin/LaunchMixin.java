package io.github.finkkk.logisticswake.mixin;

import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.kinetics.belt.transport.TransportedItemStack;
import com.yision.phantom.logistics.courier.AirCourierBeltHooks;
import io.github.finkkk.logisticswake.LogisticsWake;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;

/** 在幻翼皮带钩子处记录本单包裹的上带时刻和真正起飞的事件。 */
@Mixin(value = AirCourierBeltHooks.class, remap = false)
abstract class LaunchMixin {
    @Inject(method = "alignCourierLaunchStack", at = @At("RETURN"))
    private static void logisticswake$belt(BeltBlockEntity belt, TransportedItemStack item, CallbackInfo ci) {
        LogisticsWake.courier(belt, item.stack, false);
    }

    @Inject(method = "launchPackageCourier", at = @At("RETURN"))
    private static void logisticswake$launch(BeltBlockEntity belt, TransportedItemStack item,
                                              CallbackInfoReturnable<Boolean> result) {
        if (result.getReturnValueZ()) LogisticsWake.courier(belt, item.stack, true);
    }
}
