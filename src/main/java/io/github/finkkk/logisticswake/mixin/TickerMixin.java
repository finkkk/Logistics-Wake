package io.github.finkkk.logisticswake.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.yision.phantom.content.logistics.tunablePortableTicker.*;
import io.github.finkkk.logisticswake.LogisticsWake;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = TunablePortableTickerItem.class, remap = false)
abstract class TickerMixin {
    // Called after Phantom resolves the linked card and checks network access.
    @Inject(method = "openMenu", cancellable = true, at = @At(value = "INVOKE",
        target = "Lcom/yision/phantom/content/logistics/tunablePortableTicker/TunablePortableTickerItem;setSelectedChannel(Lnet/minecraft/world/item/ItemStack;I)V"))
    private static void logisticswake$open(ServerPlayer player, TunablePortableTickerLocator locator,
            boolean configure, CallbackInfo ci, @Local(ordinal = 0) UUID network) {
        if (!LogisticsWake.open(player, network)) ci.cancel();
    }
}
