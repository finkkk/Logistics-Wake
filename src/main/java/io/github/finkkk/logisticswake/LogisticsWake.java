package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packager.InventorySummary;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.item.miniphantom.MiniPhantomItem;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.saveddata.SavedData;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.*;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.*;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import static io.github.finkkk.logisticswake.Warehouse.*;
import static net.minecraft.commands.Commands.*;

@Mod("logisticswake")
public final class LogisticsWake {
    private static final TicketType<ChunkPos> TICKET = TicketType.create("logisticswake", Comparator.comparingLong(ChunkPos::toLong));
    private static Leases<Area> leases;
    private static Warehouse warehouse;
    private static long now;

    public LogisticsWake(ModContainer container) {
        var builder = new ModConfigSpec.Builder();
        var cooldown = builder.defineInRange("cooldownSeconds", 60, 0, 86400);
        var hold = builder.defineInRange("maxHoldSeconds", 300, 31, 86400);
        var limit = builder.defineInRange("maxChunks", 16, 1, 1024);
        container.registerConfig(ModConfig.Type.SERVER, builder.build());
        var bus = NeoForge.EVENT_BUS;
        bus.addListener((RegisterCommandsEvent e) -> commands(e));
        bus.addListener((ServerStartedEvent e) -> {
            MinecraftServer server = e.getServer();
            warehouse = server.overworld().getDataStorage().computeIfAbsent(
                new SavedData.Factory<>(Warehouse::new, Warehouse::load), "logisticswake");
            now = 0;
            leases = new Leases<>(new Tickets(server), limit.get(), hold.get() * 20L, cooldown.get() * 20L);
        });
        bus.addListener((ServerTickEvent.Post e) -> {
            if (leases != null) leases.tick(++now, id -> e.getServer().getPlayerList().getPlayer(id) != null);
        });
        bus.addListener((PlayerEvent.PlayerLoggedOutEvent e) -> {
            if (leases != null && e.getEntity() instanceof ServerPlayer player) leases.logout(player.getUUID(), now);
        });
        bus.addListener((ServerStoppingEvent e) -> {
            if (leases != null) leases.stop();
            leases = null;
            warehouse = null;
        });
    }

    // The region ticket API takes a distance from FULL (33). Distance 1 means level 32.
    record Tickets(MinecraftServer server) implements Leases.Tickets<Area> {
        public void acquire(Area a) {
            server.getLevel(a.dimension()).getChunkSource().addRegionTicket(TICKET, a.chunk(), 1, a.chunk());
        }
        public boolean ready(Area a) {
            var level = server.getLevel(a.dimension());
            return level != null && level.getChunkSource().isPositionTicking(a.chunk().toLong());
        }
        public void release(Area a) {
            var level = server.getLevel(a.dimension());
            if (level != null) level.getChunkSource().removeRegionTicket(TICKET, a.chunk(), 1, a.chunk());
        }
    }

    private static List<Route> resolve(ServerPlayer player, UUID network) {
        if (leases == null || network == null || player.isSpectator() || !player.isAlive()
            || player.server.getPlayerList().getPlayer(player.getUUID()) != player
            || !Create.LOGISTICS.mayInteract(network, player)) throw new Refusal("当前无法使用该物流网络");
        if (leases.remaining(player.getUUID(), now) > 0) throw new Refusal(cooling(player));
        var routes = warehouse.selected(network);
        if (player.server.getLevel(routes.getFirst().area().dimension()) == null) throw new Refusal("仓库所在维度不可用");
        return routes;
    }

    private static String cooling(ServerPlayer player) {
        return "取货冷却还剩 " + Math.ceilDiv(leases.remaining(player.getUUID(), now), 20L) + " 秒";
    }

    public static boolean open(ServerPlayer player, UUID network) {
        try {
            var area = resolve(player, network).getFirst().area();
            switch (leases.open(player.getUUID(), area, now)) {
                case READY -> { return true; }
                case LOADING -> throw new Refusal("正在唤醒仓库，请稍后再次右键");
                case BUSY -> throw new Refusal("当前仓库尚未释放，请稍后再试");
                case LIMIT -> throw new Refusal("已达到全服唤醒仓库上限");
                case COOLDOWN -> throw new Refusal(cooling(player));
            }
        } catch (Refusal failure) {
            player.displayClientMessage(Component.literal(failure.getMessage()), true);
        }
        return false;
    }

    private static Orders access(ServerPlayer player, UUID network) {
        var routes = resolve(player, network);
        var area = routes.getFirst().area();
        if (!area.equals(leases.active(player.getUUID(), now))) throw new Refusal("仓库已释放，请重新打开终端");
        return new Orders(player.server.getLevel(area.dimension()), routes);
    }

    public static InventorySummary stock(ServerPlayer player, UUID network) {
        try {
            return access(player, network).stock;
        } catch (Refusal failure) {
            player.displayClientMessage(Component.literal(failure.getMessage()), true);
            return new InventorySummary();
        }
    }

    public static boolean order(ServerPlayer player, UUID network, PackageOrderWithCrafts order, String address) {
        try {
            Orders local = access(player, network);
            Orders.recipient(player.server.getLevel(leases.active(player.getUUID(), now).dimension()), address);
            local.prepare(order);
            int id;
            do { id = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE); } while (leases.known(id));
            leases.begin(player.getUUID(), id, local.machines());
            local.send(id, address, order);
            return true;
        } catch (Refusal failure) {
            player.sendSystemMessage(Component.literal(failure.getMessage()));
            return false;
        }
    }

    public static void courier(BeltBlockEntity belt, ItemStack carrier, boolean launched) {
        if (leases == null || leases.pending() == 0 || !(belt.getLevel() instanceof ServerLevel level)) return;
        var box = MiniPhantomItem.copyCargoPackage(carrier);
        if (!PackageItem.hasOrderData(box)) return;
        var key = new Area(level.dimension(), new ChunkPos(belt.getBlockPos()));
        leases.observe(key, PackageItem.getOrderId(box), new Leases.Part(PackageItem.getLinkIndex(box),
            PackageItem.getIndex(box)), PackageItem.isFinal(box), launched, now);
    }

    private static void commands(RegisterCommandsEvent event) {
        var root = literal("logisticswake").requires(s -> s.hasPermission(2));
        root.then(literal("status").executes(ctx -> {
            ctx.getSource().sendSuccess(() -> Component.literal("唤醒区块 " + leases.count() + "，玩家 " + leases.players()
                + "，处理中订单 " + leases.pending() + "，输送中包裹 " + leases.onBelt()
                + "，处理中订单已交接包裹 " + leases.transferred()), false);
            return 1;
        }));
        for (String op : List.of("register", "primary", "remove")) {
            root.then(literal(op).then(argument("link", BlockPosArgument.blockPos()).executes(ctx -> {
                var source = ctx.getSource();
                var level = source.getLevel();
                var pos = BlockPosArgument.getBlockPos(ctx, "link");
                var location = GlobalPos.of(level.dimension(), pos);
                try {
                    String result = switch (op) {
                        case "register" -> {
                            if (!level.hasChunkAt(pos)) throw new Refusal("请到仓库附近登记");
                            Route r = inspect(level, pos);
                            warehouse.register(r);
                            yield "已登记区块 " + r.area().chunk() + "，取货接口 " + r.input().toShortString()
                                + "，起飞端 " + r.end().toShortString();
                        }
                        case "primary" -> {
                            warehouse.select(location);
                            yield "已指定主仓";
                        }
                        default -> {
                            if (!warehouse.remove(location)) throw new Refusal("该链接未登记");
                            yield "已移除登记";
                        }
                    };
                    source.sendSuccess(() -> Component.literal(result), true);
                    return 1;
                } catch (Refusal failure) {
                    source.sendFailure(Component.literal(failure.getMessage()));
                    return 0;
                }
            })));
        }
        event.getDispatcher().register(root);
    }
}
