package io.github.finkkk.logisticswake.mixin;

import com.yision.phantom.content.logistics.tunablePortableTicker.*;
import io.github.finkkk.logisticswake.LogisticsWake;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 终端菜单打开完成后通知物流唤醒刷新按钮状态。 */
@Mixin(value = TunablePortableTickerItem.class, remap = false)
abstract class TickerMixin {
    @Inject(method = "openMenu", at = @At("RETURN"))
    private static void logisticswake$open(ServerPlayer player, TunablePortableTickerLocator locator,
            boolean configure, CallbackInfo ci) {
        if (!configure && player.containerMenu instanceof TunablePortableTickerMenu menu
            && menu.locator.equals(locator) && menu.stillValid(player)) LogisticsWake.terminalOpened(player, menu);
    }
}
