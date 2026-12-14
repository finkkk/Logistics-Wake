package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packager.InventorySummary;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.item.miniphantom.MiniPhantomItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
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
import static net.minecraft.commands.Commands.literal;

@Mod("logisticswake")
public final class LogisticsWake {
    private static final TicketType<ChunkPos> TICKET = TicketType.create("logisticswake", Comparator.comparingLong(ChunkPos::toLong));
    // Ticket level changes can remain queued until the next chunk tick.
    private static final Set<Area> recentlyReleased = new HashSet<>();
    private static Leases<Area> leases;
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
            now = 0;
            leases = new Leases<>(new Tickets(server), limit.get(), hold.get() * 20L, cooldown.get() * 20L);
        });
        bus.addListener((ServerTickEvent.Post e) -> {
            recentlyReleased.clear();
            if (leases != null) leases.tick(++now, id -> e.getServer().getPlayerList().getPlayer(id) != null);
        });
        bus.addListener((PlayerEvent.PlayerLoggedOutEvent e) -> {
            if (leases != null && e.getEntity() instanceof ServerPlayer player) leases.logout(player.getUUID(), now);
        });
        bus.addListener((ServerStoppingEvent e) -> {
            if (leases != null) leases.stop();
            leases = null;
            recentlyReleased.clear();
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
            if (level != null) {
                level.getChunkSource().removeRegionTicket(TICKET, a.chunk(), 1, a.chunk());
                recentlyReleased.add(a);
            }
        }
    }

    private static void checkAccess(ServerPlayer player, UUID network) {
        if (leases == null || network == null || player.isSpectator() || !player.isAlive()
            || player.server.getPlayerList().getPlayer(player.getUUID()) != player
            || !Create.LOGISTICS.mayInteract(network, player)) throw new Refusal("当前无法使用该物流网络");
    }

    public static boolean usesNative(ServerPlayer player, UUID network) {
        var links = links(network);
        boolean available = false;
        for (GlobalPos link : links) {
            var area = Area.at(link);
            var level = player.server.getLevel(area.dimension());
            if (level == null) continue;
            // Our level-32 ticket alone cannot make this chunk entity ticking.
            boolean wakeTicket = leases != null && (leases.holds(area) || recentlyReleased.contains(area));
            boolean idleDimension = ((WarehouseTickAccess) level).logisticswake$isDimensionIdle();
            if (wakeTicket && (idleDimension || !level.isPositionEntityTicking(link.pos()))) return false;
            if (idleDimension) continue;
            if (level.getChunkSource().isPositionTicking(area.chunk().toLong())) available = true;
        }
        return available;
    }

    public static boolean hasWakingChunks(ResourceKey<Level> dimension) {
        return leases != null && leases.holdsMatching(area -> area.dimension().equals(dimension));
    }

    public static boolean isWakingChunk(ResourceKey<Level> dimension, BlockPos position) {
        return leases != null && leases.holds(new Area(dimension, new ChunkPos(position)));
    }

    private static ServerLevel warehouseLevel(ServerPlayer player, Area area) {
        var level = player.server.getLevel(area.dimension());
        if (level == null) throw new Refusal("仓库所在维度不可用");
        return level;
    }

    private static String cooling(ServerPlayer player) {
        return "取货冷却还剩 " + Math.ceilDiv(leases.remaining(player.getUUID(), now), 20L) + " 秒";
    }

    private static Component wakeMessage(String message) {
        return Component.literal("[物流唤醒] " + message);
    }

    public static boolean open(ServerPlayer player, UUID network) {
        if (usesNative(player, network)) return true;
        try {
            checkAccess(player, network);
            var links = links(network);
            var area = singleArea(links);
            var level = warehouseLevel(player, area);
            boolean needsFirstTick = ((WarehouseTickAccess) level).logisticswake$isDimensionIdle() && !leases.holds(area);
            switch (leases.open(player.getUUID(), area, now)) {
                case READY -> {
                    if (needsFirstTick) throw new Refusal("正在唤醒仓库，请稍后再次右键");
                    try {
                        inspectRoutes(level, links, network, null);
                    } catch (Refusal failure) {
                        leases.rejectLayout(player.getUUID(), area, now);
                        throw failure;
                    }
                    if (leases.confirm(player.getUUID())) {
                        player.sendSystemMessage(wakeMessage("仓库已唤醒，可以取货了"));
                    }
                    return true;
                }
                case LOADING -> throw new Refusal("正在唤醒仓库，请稍后再次右键");
                case BUSY -> throw new Refusal("当前仓库尚未释放，请稍后再试");
                case LIMIT -> throw new Refusal("已达到全服唤醒仓库上限");
                case COOLDOWN -> throw new Refusal(cooling(player));
            }
        } catch (Refusal failure) {
            player.displayClientMessage(wakeMessage(failure.getMessage()), true);
        }
        return false;
    }

    private static Orders access(ServerPlayer player, UUID network, String address) {
        checkAccess(player, network);
        var links = links(network);
        var area = singleArea(links);
        if (!area.equals(leases.active(player.getUUID(), now))) throw new Refusal("仓库已释放，请重新打开终端");
        var level = warehouseLevel(player, area);
        return new Orders(level, inspectRoutes(level, links, network, address));
    }

    public static InventorySummary stock(ServerPlayer player, UUID network) {
        try {
            return access(player, network, null).stock;
        } catch (Refusal failure) {
            player.displayClientMessage(wakeMessage(failure.getMessage()), true);
            return new InventorySummary();
        }
    }

    public static boolean order(ServerPlayer player, UUID network, PackageOrderWithCrafts order, String address) {
        try {
            Orders local = access(player, network, address);
            Orders.recipient(player.server.getLevel(leases.active(player.getUUID(), now).dimension()), address);
            local.prepare(order);
            int id;
            do { id = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE); } while (leases.known(id));
            leases.begin(player.getUUID(), id, local.machines());
            local.send(id, address, order);
            player.sendSystemMessage(wakeMessage("已从临时唤醒的仓库提交取货订单"));
            return true;
        } catch (Refusal failure) {
            player.sendSystemMessage(wakeMessage(failure.getMessage()));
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
        event.getDispatcher().register(root);
    }
}
