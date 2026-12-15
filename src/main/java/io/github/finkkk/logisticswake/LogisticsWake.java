package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packager.InventorySummary;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.logging.LogUtils;
import com.yision.phantom.item.miniphantom.MiniPhantomItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.*;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.*;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import static io.github.finkkk.logisticswake.Warehouse.*;
import static net.minecraft.commands.Commands.literal;
import static net.minecraft.commands.Commands.argument;

@Mod("logisticswake")
public final class LogisticsWake {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long STOCK_CACHE_TICKS = 20;
    private static final Map<Area, StockSnapshot> stockCache = new HashMap<>();
    private record QueuedOrder(int id, UUID network, PackageOrderWithCrafts order, String address) {}
    private static final Map<UUID, Area> opening = new HashMap<>();
    private static final Map<UUID, UUID> remoteSessions = new HashMap<>();
    private static final Map<UUID, QueuedOrder> queuedOrders = new HashMap<>();
    private static final Set<Integer> orderIds = new HashSet<>();
    private static Settings settings;
    private static WakeTickets tickets;
    private static Leases<Area> leases;
    private static long now;

    public LogisticsWake(ModContainer container) {
        settings = Settings.create();
        container.registerConfig(ModConfig.Type.SERVER, settings.spec());
        var bus = NeoForge.EVENT_BUS;
        bus.addListener((RegisterCommandsEvent e) -> commands(e));
        bus.addListener((ServerStartedEvent e) -> {
            MinecraftServer server = e.getServer();
            now = 0;
            tickets = new WakeTickets(server, settings.limit()::get, settings.chunkLimit()::get);
            leases = new Leases<>(tickets, () -> settings.hold().get() * 20L, () -> settings.cooldown().get() * 20L,
                () -> settings.idle().get() * 20L);
        });
        bus.addListener((ServerTickEvent.Post e) -> {
            if (leases == null) return;
            tickets.clearRecentlyReleased();
            var players = e.getServer().getPlayerList();
            leases.tick(++now, id -> players.getPlayer(id) != null, id -> {
                var player = players.getPlayer(id);
                if (player == null) return;
                String message = maxHoldMessage() + "，已释放本次唤醒额度";
                if (leases.remaining(id, now) > 0) message += "。" + cooling(player);
                player.sendSystemMessage(wakeMessage(message));
            });
            finishOpening(e.getServer());
            dispatch(e.getServer());
            if (now % STOCK_CACHE_TICKS == 0) stockCache.values().removeIf(snapshot -> snapshot.expiresAt() <= now);
        });
        bus.addListener((PlayerEvent.PlayerLoggedOutEvent e) -> {
            if (leases == null || !(e.getEntity() instanceof ServerPlayer player)) return;
            UUID id = player.getUUID();
            opening.remove(id);
            remoteSessions.remove(id);
            var queued = queuedOrders.remove(id);
            if (queued != null) cancelQueued(id, queued);
            leases.logout(id, now);
        });
        bus.addListener((ServerStoppingEvent e) -> {
            if (leases != null) leases.stop();
            leases = null;
            tickets = null;
            stockCache.clear();
            opening.clear();
            remoteSessions.clear();
            queuedOrders.clear();
            orderIds.clear();
        });
    }

    private record Setting(String key, int min, int max, ModConfigSpec.IntValue value) {
        static Setting define(ModConfigSpec.Builder builder, String key, int initial, int min, int max) {
            return new Setting(key, min, max, builder.defineInRange(key, initial, min, max));
        }
        int get() { return value.get(); }
    }

    private record Settings(Setting cooldown, Setting hold, Setting limit, Setting chunkLimit, Setting idle, ModConfigSpec spec) {
        static Settings create() {
            var builder = new ModConfigSpec.Builder();
            var cooldown = Setting.define(builder, "cooldownSeconds", 60, 0, 86400);
            var hold = Setting.define(builder, "maxHoldSeconds", 300, 1, 86400);
            var limit = Setting.define(builder, "maxWarehouses", 3, 1, 1024);
            var chunkLimit = Setting.define(builder, "maxWakeChunks", 16, 1, 1024);
            var idle = Setting.define(builder, "idleReleaseSeconds", 30, 1, 86400);
            return new Settings(cooldown, hold, limit, chunkLimit, idle, builder.build());
        }
        List<Setting> entries() { return List.of(cooldown, hold, limit, chunkLimit, idle); }
    }

    private record StockSnapshot(InventorySummary stock, long expiresAt) {}
    private record Access(ServerLevel level, Area area, Set<GlobalPos> links) {}

    private static void checkAccess(ServerPlayer player, UUID network) {
        if (leases == null || network == null || player.isSpectator() || !player.isAlive()
            || player.server.getPlayerList().getPlayer(player.getUUID()) != player
            || !Create.LOGISTICS.mayInteract(network, player)) throw new Refusal("当前无法使用该物流网络");
    }

    public static boolean usesNative(ServerPlayer player, UUID network) {
        return leases != null && network != null && !network.equals(remoteSessions.get(player.getUUID()))
            && nativeAvailable(player, network);
    }

    private static boolean nativeAvailable(ServerPlayer player, UUID network) {
        var links = links(network);
        if (links.isEmpty()) return true;
        try {
            var dimensions = new HashMap<ResourceKey<Level>, Set<GlobalPos>>();
            for (GlobalPos link : links) dimensions.computeIfAbsent(link.dimension(), ignored -> new HashSet<>()).add(link);
            for (var group : dimensions.entrySet()) {
                var level = player.server.getLevel(group.getKey());
                if (level == null || ((WarehouseTickAccess) level).logisticswake$isDimensionIdle()) return false;
                var footprint = new Footprint(chunk -> level.getChunkSource().isPositionTicking(chunk.toLong())
                    && (!tickets.affects(level.dimension(), chunk) || level.isPositionEntityTicking(chunk.getMiddleBlockPosition(64))));
                supplies(level, footprint, group.getValue(), network, false);
            }
            return true;
        } catch (Loading | Refusal e) {
            return false;
        }
    }

    public static boolean hasWakingChunks(ResourceKey<Level> dimension) {
        return tickets != null && tickets.runsIn(dimension);
    }

    public static boolean isWakingChunk(ResourceKey<Level> dimension, BlockPos position) {
        return tickets != null && tickets.runs(dimension, new ChunkPos(position));
    }

    private static ServerLevel warehouseLevel(ServerPlayer player, Area area) {
        var level = player.server.getLevel(area.dimension());
        if (level == null) throw new Refusal("仓库所在维度不可用");
        return level;
    }

    private static String cooling(ServerPlayer player) {
        return "取货冷却还剩 " + Math.ceilDiv(leases.remaining(player.getUUID(), now), 20L) + " 秒";
    }

    private static String maxHoldMessage() {
        return "已达到最长唤醒时间（" + settings.hold().get() + " 秒）";
    }

    private static Component wakeMessage(String message) {
        return Component.literal("[物流唤醒] " + message);
    }

    private static void loadingMessage(ServerPlayer player) {
        player.displayClientMessage(wakeMessage("正在唤醒仓库，请稍后再次右键"), true);
    }

    public static boolean open(ServerPlayer player, UUID network) {
        UUID playerId = player.getUUID();
        try {
            checkAccess(player, network);
            var current = leases.current(playerId, now);
            if ((current == null || !network.equals(current.network())) && nativeAvailable(player, network)) {
                remoteSessions.remove(playerId);
                if (opening.remove(playerId) != null) leases.cancelUnconfirmed(playerId, now);
                return true;
            }
            var links = links(network);
            var area = areaFor(network, links);
            var start = linkChunks(links);
            tickets.checkLimit(start);
            var result = leases.open(playerId, area, now);
            switch (result) {
                case BUSY -> throw new Refusal("当前仓库尚未释放，请稍后再试");
                case LIMIT -> throw new Refusal("已达到全服同时唤醒的仓库上限（"
                    + tickets.warehouses() + "/" + settings.limit().get() + "），请等待已有仓库释放");
                case COOLDOWN -> throw new Refusal(cooling(player));
                case MAX_HOLD -> throw new Refusal(maxHoldMessage());
                case LOADING, READY -> {}
            }
            tickets.include(area, start);
            if (result != Leases.Result.READY || !tickets.ready(area)) {
                opening.put(playerId, area);
                loadingMessage(player);
                return false;
            }
            try {
                readStock(new Access(warehouseLevel(player, area), area, links));
            } catch (Loading e) {
                opening.put(playerId, area);
                loadingMessage(player);
                return false;
            }
            opening.remove(playerId);
            remoteSessions.put(playerId, network);
            if (leases.confirm(playerId, now)) {
                player.sendSystemMessage(wakeMessage("仓库已唤醒，可以查看库存"));
            }
            return true;
        } catch (Refusal failure) {
            var pending = opening.get(playerId);
            if (pending != null && pending.network().equals(network)) opening.remove(playerId);
            var current = leases == null ? null : leases.current(playerId, now);
            if (current != null && current.network().equals(network)) leases.cancelUnconfirmed(playerId, now);
            player.displayClientMessage(wakeMessage(failure.getMessage()), true);
            return false;
        }
    }

    private static Access access(ServerPlayer player, UUID network, boolean fromTerminal) {
        checkAccess(player, network);
        var id = player.getUUID();
        if (leases.remaining(id, now) > 0) throw new Refusal(cooling(player));
        if (leases.reachedMaxHold(id, now)) throw new Refusal(maxHoldMessage());
        var area = leases.active(id, now);
        if (area == null || !network.equals(area.network()) || (fromTerminal && !network.equals(remoteSessions.get(id))))
            throw new Refusal("仓库已释放，请重新打开终端");
        var links = links(network);
        if (!areaFor(network, links).equals(area)) throw new Refusal("仓库所在维度已改变，请重新打开终端");
        return new Access(warehouseLevel(player, area), area, links);
    }

    private static Orders discover(Access access) {
        var footprint = new Footprint(chunk -> WakeTickets.readable(access.level(), chunk));
        try {
            return new Orders(supplies(access.level(), footprint, access.links(), access.area().network(), true));
        } catch (Loading | Refusal expected) {
            throw expected;
        } catch (RuntimeException failure) {
            LOGGER.warn("Could not read warehouse {}", access.area(), failure);
            throw new Refusal("有容器读取失败，无法确认完整库存");
        } finally {
            tickets.include(access.area(), footprint.chunks);
        }
    }

    private static InventorySummary readStock(Access access) {
        var stock = discover(access).stock;
        stockCache.put(access.area(), new StockSnapshot(stock, now + STOCK_CACHE_TICKS));
        return stock;
    }

    private static void finishOpening(MinecraftServer server) {
        for (var iterator = opening.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            var request = entry.getValue();
            var player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null || !request.equals(leases.current(entry.getKey(), now))) {
                iterator.remove();
                continue;
            }
            if (!tickets.ready(request)) continue;
            try {
                checkAccess(player, request.network());
                var links = links(request.network());
                if (!areaFor(request.network(), links).equals(request)) throw new Refusal("仓库所在维度已改变，请重新打开终端");
                readStock(new Access(warehouseLevel(player, request), request, links));
                iterator.remove();
            } catch (Loading ignored) {
                // Discovery has requested the next set of chunks.
            } catch (Refusal failure) {
                iterator.remove();
                leases.cancelUnconfirmed(player.getUUID(), now);
                player.displayClientMessage(wakeMessage(failure.getMessage()), true);
            }
        }
    }

    public static InventorySummary stock(ServerPlayer player, UUID network) {
        return stock(player, network, false);
    }

    public static InventorySummary accurateStock(ServerPlayer player, UUID network) {
        return stock(player, network, true);
    }

    private static InventorySummary stock(ServerPlayer player, UUID network, boolean accurate) {
        try {
            var access = access(player, network, true);
            var cached = stockCache.get(access.area());
            if (!accurate && cached != null && now < cached.expiresAt()) return cached.stock();
            return readStock(access);
        } catch (Loading e) {
            loadingMessage(player);
        } catch (Refusal failure) {
            player.displayClientMessage(wakeMessage(failure.getMessage()), true);
        }
        return new InventorySummary();
    }

    public static boolean order(ServerPlayer player, UUID network, PackageOrderWithCrafts order, String address) {
        UUID playerId = player.getUUID();
        try {
            var access = access(player, network, true);
            Orders.recipient(access.level(), address);
            if (queuedOrders.containsKey(playerId)) throw new Refusal("上一笔订单正在准备发货，请稍候");
            var local = discover(access);
            local.prepare(order);
            int id;
            do { id = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE); } while (!orderIds.add(id));
            queuedOrders.put(playerId, new QueuedOrder(id, network, order, address));
            leases.preparing(playerId, true);
            player.sendSystemMessage(wakeMessage("正在准备本单的发货线路"));
            return true;
        } catch (Loading e) {
            loadingMessage(player);
        } catch (Refusal failure) {
            player.sendSystemMessage(wakeMessage(failure.getMessage()));
        }
        return false;
    }

    private static void dispatch(MinecraftServer server) {
        for (var iterator = queuedOrders.entrySet().iterator(); iterator.hasNext();) {
            var entry = iterator.next();
            var request = entry.getValue();
            var player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                cancelQueued(entry.getKey(), request);
                iterator.remove();
                continue;
            }
            Access access;
            Orders local;
            try {
                access = access(player, request.network(), false);
                if (!tickets.ready(access.area())) continue;
                local = prepareDispatch(access, request);
            } catch (Loading ignored) {
                // Keep the order queued while the next piece of the route loads.
                continue;
            } catch (Refusal failure) {
                cancelQueued(entry.getKey(), request);
                iterator.remove();
                player.sendSystemMessage(wakeMessage(failure.getMessage()));
                continue;
            } catch (RuntimeException failure) {
                cancelQueued(entry.getKey(), request);
                iterator.remove();
                LOGGER.error("Could not prepare dispatch for order {}", request.id(), failure);
                player.sendSystemMessage(wakeMessage("发货线路检查失败，订单已取消"));
                continue;
            }
            if (local == null) continue;
            leases.begin(player.getUUID(), request.id(), local.machines());
            iterator.remove();
            stockCache.remove(access.area());
            try {
                local.send(request.id(), request.address(), request.order());
                player.sendSystemMessage(wakeMessage("已从临时唤醒的仓库提交取货订单"));
            } catch (RuntimeException failure) {
                LOGGER.error("Packaging failed for order {}", request.id(), failure);
                player.sendSystemMessage(wakeMessage("打包过程异常，已有包裹可能在发货线路上，请检查打包机"));
            }
        }
        if (orderIds.isEmpty()) return;
        var queuedIds = new HashSet<Integer>();
        for (var order : queuedOrders.values()) queuedIds.add(order.id());
        orderIds.removeIf(id -> {
            if (queuedIds.contains(id) || leases.known(id)) return false;
            tickets.demote(id);
            return true;
        });
    }

    private static Orders prepareDispatch(Access access, QueuedOrder request) {
        Orders.recipient(access.level(), request.address());
        var local = discover(access);
        local.prepare(request.order());
        var route = new Footprint(chunk -> WakeTickets.readable(access.level(), chunk));
        try {
            local.findDispatchChunks(access.level(), route, request.address());
        } finally {
            tickets.include(access.area(), route.chunks);
        }
        if (tickets.promote(access.area(), request.id(), route.working, route.dropFunnels)
            || !tickets.dispatchReady(access.level(), route.working)) return null;
        local.checkExtractable();
        return local;
    }

    public static void tickCourierDrops(ServerLevel level, boolean dimensionIdle) {
        if (leases == null || leases.pending() == 0 || !tickets.runsIn(level.dimension())) return;
        Set<ItemEntity> drops = new HashSet<>();
        for (BlockPos funnel : tickets.dropFunnels(level.dimension())) {
            if (!dimensionIdle && level.isPositionEntityTicking(funnel)) continue;
            var area = new AABB(funnel.below()).expandTowards(0, 1, 0).inflate(0.35);
            drops.addAll(level.getEntitiesOfClass(ItemEntity.class, area, item -> {
                if (!dimensionIdle && level.isPositionEntityTicking(item.blockPosition())) return false;
                // A previous wake can leave a loaded carrier blocking the funnel after a restart or timeout.
                return MiniPhantomItem.hasCargo(item.getItem());
            }));
        }
        // Plain funnels drop an item entity. Block-ticking tickets only run the belt below it.
        for (ItemEntity drop : drops) {
            if (drop.isAlive()) level.tickNonPassenger(drop);
        }
    }

    private static void cancelQueued(UUID player, QueuedOrder request) {
        tickets.demote(request.id());
        orderIds.remove(request.id());
        leases.preparing(player, false);
    }

    public static void courier(BeltBlockEntity belt, ItemStack carrier, boolean launched) {
        if (leases == null || leases.pending() == 0 || !(belt.getLevel() instanceof ServerLevel level)) return;
        if (!isWakingChunk(level.dimension(), belt.getBlockPos())) return;
        var box = MiniPhantomItem.copyCargoPackage(carrier);
        if (!PackageItem.hasOrderData(box)) return;
        int id = PackageItem.getOrderId(box);
        leases.observe(area -> area.dimension().equals(level.dimension()) && tickets.dispatchContains(id, belt.getBlockPos()),
            id, new Leases.Part(PackageItem.getLinkIndex(box), PackageItem.getIndex(box)), PackageItem.isFinal(box), launched, now);
    }

    private static void commands(RegisterCommandsEvent event) {
        var root = literal("logisticswake").requires(s -> s.hasPermission(2));
        root.then(literal("status").executes(ctx -> {
            ctx.getSource().sendSuccess(() -> Component.literal("唤醒仓库 " + tickets.warehouses() + " / " + settings.limit().get()
                + "，实际区块 " + tickets.chunks() + "，玩家 " + leases.players()
                + "，处理中订单 " + leases.pending() + "，输送中包裹 " + leases.onBelt()
                + "，处理中订单已交接包裹 " + leases.transferred()), false);
            return 1;
        }));
        var config = literal("config").executes(ctx -> {
            for (Setting option : settings.entries()) {
                ctx.getSource().sendSuccess(() -> wakeMessage(option.key() + " = " + option.get()), false);
            }
            return 1;
        });
        for (Setting option : settings.entries()) {
            config.then(literal(option.key()).executes(ctx -> {
                ctx.getSource().sendSuccess(() -> wakeMessage(option.key() + " = " + option.get()), false);
                return 1;
            }).then(argument("value", IntegerArgumentType.integer(option.min(), option.max())).executes(ctx -> {
                int value = IntegerArgumentType.getInteger(ctx, "value");
                option.value().set(value);
                settings.spec().save();
                String timing = "，已即时应用";
                ctx.getSource().sendSuccess(() -> wakeMessage(option.key() + " = " + value + timing), true);
                return 1;
            })));
        }
        root.then(config);
        event.getDispatcher().register(root);
    }
}
