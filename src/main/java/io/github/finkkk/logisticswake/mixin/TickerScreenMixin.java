package io.github.finkkk.logisticswake.mixin;

import com.yision.phantom.content.logistics.tunablePortableTicker.TunablePortableTickerScreen;
import io.github.finkkk.logisticswake.WakeStatus;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 在幻翼便携终端界面上添加「远程唤醒仓库」按钮。
 * 按钮位置依赖幻翼 1.0.4 的界面布局，升级幻翼版本时需要复核。
 */
@Mixin(value = TunablePortableTickerScreen.class, remap = false)
abstract class TickerScreenMixin extends Screen {
    @Unique private Button logisticswake$button;

    protected TickerScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void logisticswake$addWakeButton(CallbackInfo ci) {
        var screen = (TunablePortableTickerScreen) (Object) this;
        var menu = screen.getMenu();
        logisticswake$button = addRenderableWidget(Button.builder(Component.literal("远程唤醒仓库"), button -> {
            if (minecraft == null || minecraft.getConnection() == null || menu.switchingChannel) return;
            WakeStatus.waitForServer(menu);
            logisticswake$updateWakeButton();
            // 走命令而不是自定义唤醒包，这样只装服务端的原版客户端也能看到并点击聊天栏里的同一入口。
            minecraft.getConnection().sendCommand("logisticswake wake " + menu.sessionId);
        }).bounds(screen.getGuiLeft() + 59, screen.getGuiTop() + 53, 112, 20).build());
        logisticswake$updateWakeButton();
    }

    @Inject(method = "containerTick", at = @At("TAIL"))
    private void logisticswake$refreshWakeButton(CallbackInfo ci) {
        logisticswake$updateWakeButton();
    }

    @Inject(method = "mouseClicked", at = @At("HEAD"), cancellable = true)
    private void logisticswake$clickWakeButton(double x, double y, int mouseButton, CallbackInfoReturnable<Boolean> cir) {
        if (logisticswake$button != null && logisticswake$button.mouseClicked(x, y, mouseButton)) cir.setReturnValue(true);
    }

    @Unique
    private void logisticswake$updateWakeButton() {
        if (logisticswake$button == null) return;
        var menu = ((TunablePortableTickerScreen) (Object) this).getMenu();
        int state = WakeStatus.clientState(menu);
        logisticswake$button.visible = !menu.switchingChannel && (state == WakeStatus.AVAILABLE || state == WakeStatus.LOADING);
        logisticswake$button.active = logisticswake$button.visible && state == WakeStatus.AVAILABLE;
        logisticswake$button.setMessage(Component.literal(state == WakeStatus.LOADING ? "正在唤醒仓库…" : "远程唤醒仓库"));
    }
}
