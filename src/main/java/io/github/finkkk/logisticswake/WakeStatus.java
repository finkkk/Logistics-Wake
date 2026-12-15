package io.github.finkkk.logisticswake;

import com.yision.phantom.content.logistics.tunablePortableTicker.TunablePortableTickerMenu;
import net.minecraft.core.UUIDUtil;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.NetworkRegistry;

import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;

/**
 * 服务端发给便携终端的按钮状态包。状态按当前打开的菜单缓存在客户端，
 * 仅用于控制「远程唤醒仓库」按钮，不参与服务端的权限或计时判断。
 */
public record WakeStatus(UUID session, int state) implements CustomPacketPayload {
    // HIDDEN：原版流程可用（或客户端过旧没有下单通道）；AVAILABLE：可主动唤醒；LOADING：正在加载；READY：可远程下单。
    public static final int HIDDEN = 0, AVAILABLE = 1, LOADING = 2, READY = 3;
    public static final Type<WakeStatus> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("logisticswake", "wake_status"));
    private static final StreamCodec<RegistryFriendlyByteBuf, WakeStatus> CODEC = StreamCodec.composite(
        UUIDUtil.STREAM_CODEC, WakeStatus::session, ByteBufCodecs.VAR_INT, WakeStatus::state, WakeStatus::new);
    // 只在客户端主线程读写；菜单关闭并被回收后条目会自动消失。
    private static final Map<TunablePortableTickerMenu, Integer> CLIENT_STATES = new WeakHashMap<>();

    static void register(RegisterPayloadHandlersEvent event) {
        event.registrar("1").optional().playToClient(TYPE, CODEC, (payload, context) -> {
            if (context.player().containerMenu instanceof TunablePortableTickerMenu menu
                && menu.sessionId.equals(payload.session())) CLIENT_STATES.put(menu, payload.state());
        }).playToServer(WakeOrder.TYPE, WakeOrder.CODEC, (payload, context) -> {
            if (context.player() instanceof ServerPlayer player) payload.submit(player);
        });
    }

    @Override public Type<WakeStatus> type() { return TYPE; }

    static boolean supported(ServerPlayer player) {
        return NetworkRegistry.hasChannel(player.connection, TYPE.id());
    }

    static void send(ServerPlayer player, TunablePortableTickerMenu menu, int state) {
        if (!supported(player)) return;
        // 只装有状态通道的旧客户端可以显示按钮，但不能直接下单，所以就绪后隐藏按钮并沿用原版下单包。
        int compatibleState = state == READY && !NetworkRegistry.hasChannel(player.connection, WakeOrder.TYPE.id()) ? HIDDEN : state;
        PacketDistributor.sendToPlayer(player, new WakeStatus(menu.sessionId, compatibleState));
    }

    public static int clientState(TunablePortableTickerMenu menu) {
        return CLIENT_STATES.getOrDefault(menu, HIDDEN);
    }

    public static void waitForServer(TunablePortableTickerMenu menu) {
        // 点击按钮后先标成加载中，服务器的状态包会覆盖这个临时值。
        CLIENT_STATES.put(menu, LOADING);
    }
}
