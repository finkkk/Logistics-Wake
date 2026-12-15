package io.github.finkkk.logisticswake;

import com.mojang.logging.LogUtils;
import com.simibubi.create.Create;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packager.InventorySummary;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.yision.phantom.content.logistics.tunablePortableTicker.TunablePortableTickerMenu;
import com.yision.phantom.item.miniphantom.MiniPhantomItem;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.Level;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import org.slf4j.Logger;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.github.finkkk.logisticswake.Warehouse.*;

/**
 * 模组入口和唤醒流程的调度中心。
 * 事件、命令和网络包都在服务端主线程执行；跨 tick 的会话状态保存在这些静态字段中。
 * 区块票据和租约计时的细节分别由 {@link WakeTickets} 和 {@link Leases} 负责。
 */
@Mod("logisticswake")
public final class LogisticsWake {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final long STOCK_CACHE_TICKS = 20;
    private static final Map<Area, StockSnapshot> stockCache = new HashMap<>();
    private record QueuedOrder(int id, UUID network, PackageOrderWithCrafts order, String address) {}
    // 以下状态只由服务端主线程读写，并在服务器启动/停止或玩家下线时同步清理。
    private static final Map<UUID, Area> opening = new HashMap<>(); // 已申请唤醒，库存尚未读完
    private static final Map<UUID, UUID> remoteSessions = new HashMap<>(); // 已就绪的远程频道
    private static final Map<UUID, TunablePortableTickerMenu> terminalOffers = new HashMap<>(); // 供聊天栏命令校验最近打开的终端
    private static final Map<UUID, QueuedOrder> queuedOrders = new HashMap<>(); // 等待发货区域就绪的订单
    private static final Set<Integer> orderIds = new HashSet<>(); // 正在排队或追踪交接的订单号
    private static WakeSettings settings;
    private static WakeTickets tickets;
    private static Leases<Area> leases;
    private static long now;

    public LogisticsWake(ModContainer container) {
        settings = WakeSettings.create();
        container.registerConfig(ModConfig.Type.SERVER, settings.spec());
        container.getEventBus().addListener(WakeStatus::register);
        var bus = NeoForge.EVENT_BUS;
        bus.addListener((RegisterCommandsEvent e) -> WakeCommands.register(e));
        bus.addListener((ServerStartedEvent e) -> {
            MinecraftServer server = e.getServer();
            now = 0;
            tickets = new WakeTickets(server, settings::limit, settings::chunkLimit);
            leases = new Leases<>(tickets, settings::holdTicks, settings::cooldownTicks, settings::idleTicks);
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
            terminalOffers.remove(id);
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
            terminalOffers.clear();
            queuedOrders.clear();
            orderIds.clear();
        });
    }

    private record StockSnapshot(InventorySummary stock, long expiresAt) {}
    private record Access(ServerLevel level, Area area, Set<GlobalPos> links) {}

    private static void checkAccess(ServerPlayer player, UUID network) {
        if (leases == null || network == null || player.isSpectator() || !player.isAlive()
            || player.server.getPlayerList().getPlayer(player.getUUID()) != player
            || !Create.LOGISTICS.mayInteract(network, player)) throw new Refusal("当前无法使用该物流网络");
    }

    /** 当前频道是否可以直接走幻翼原有的库存与下单流程。 */
    public static boolean usesNative(ServerPlayer player, UUID network) {
        if (leases == null || network == null || remoteReady(player, network)) return false;
        var pending = opening.get(player.getUUID());
        return (pending == null || !network.equals(pending.network())) && nativeAvailable(player, network);
    }

    /** 只有当前仍活跃且已确认的远程会话才算就绪。 */
    private static boolean remoteReady(ServerPlayer player, UUID network) {
        if (leases == null || network == null || !network.equals(remoteSessions.get(player.getUUID()))) return false;
        var area = leases.active(player.getUUID(), now);
        return area != null && network.equals(area.network());
    }

    /** 终端菜单打开后推送按钮状态；未安装本模组的客户端只收到一条可点击的命令提示。 */
    public static void terminalOpened(ServerPlayer player, TunablePortableTickerMenu menu) {
        terminalOffers.put(player.getUUID(), menu);
        boolean local = usesNative(player, menu.sessionNetwork);
        int state = terminalState(player, menu.sessionNetwork, local);
        WakeStatus.send(player, menu, state);
        if (!WakeStatus.supported(player) && state == WakeStatus.AVAILABLE) {
            var action = Component.literal("远程唤醒仓库").withStyle(style -> style
                .withUnderlined(true).withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/logisticswake wake " + menu.sessionId)));
            player.sendSystemMessage(wakeMessage("关闭界面后可在聊天栏点击 ").copy().append(action));
        }
    }

    public static void sendTerminalStatus(ServerPlayer player, UUID network, boolean local) {
        if (player.containerMenu instanceof TunablePortableTickerMenu menu && menu.sessionNetwork.equals(network))
            WakeStatus.send(player, menu, terminalState(player, network, local));
    }

    private static int terminalState(ServerPlayer player, UUID network, boolean local) {
        if (local) return WakeStatus.HIDDEN;
        if (remoteReady(player, network)) return WakeStatus.READY;
        var pending = opening.get(player.getUUID());
        return pending != null && network.equals(pending.network()) ? WakeStatus.LOADING : WakeStatus.AVAILABLE;
    }

    /** 所有供货链接都按原版流程正常运行时不占用唤醒额度，逐维度检查链接、打包机和容器所在区块。 */
    private static boolean nativeAvailable(ServerPlayer player, UUID network) {
        var links = links(network);
        if (links.isEmpty()) return true;
        try {
            var dimensions = new HashMap<ResourceKey<Level>, Set<GlobalPos>>();
            for (GlobalPos link : links) dimensions.computeIfAbsent(link.dimension(), ignored -> new HashSet<>()).add(link);
            for (var group : dimensions.entrySet()) {
                var level = player.server.getLevel(group.getKey());
                if (level == null || ((WarehouseTickAccess) level).logisticswake$isDimensionIdle()) return false;
                var footprint = new Footprint(chunk -> nativeChunkTicking(level, chunk));
                supplies(level, footprint, group.getValue(), network, false);
            }
            return true;
        } catch (Loading | Refusal e) {
            return false;
        }
    }

    private static boolean nativeChunkTicking(ServerLevel level, ChunkPos chunk) {
        if (!level.getChunkSource().isPositionTicking(chunk.toLong())
            || !level.isPositionEntityTicking(chunk.getMiddleBlockPosition(64))) return false;
        if (!tickets.affects(level.dimension(), chunk) || level.getForcedChunks().contains(chunk.toLong())) return true;

        // 重叠的发货票据会让区块保持运行，但不能因此把玩家模拟距离内的原生仓库判成需要唤醒。
        int distance = level.getServer().getPlayerList().getSimulationDistance();
        boolean spectatorsLoadChunks = level.getGameRules().getBoolean(GameRules.RULE_SPECTATORSGENERATECHUNKS);
        return level.players().stream().anyMatch(player -> (spectatorsLoadChunks || !player.isSpectator())
            && player.chunkPosition().getChessboardDistance(chunk) <= distance);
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
        return "已达到最长唤醒时间（" + settings.holdSeconds() + " 秒）";
    }

    static Component wakeMessage(String message) {
        return Component.literal("[物流唤醒] " + message);
    }

    private static void loadingMessage(ServerPlayer player) {
        player.displayClientMessage(wakeMessage("正在唤醒仓库，库存就绪后会自动刷新"), true);
    }

    /**
     * 请求打开频道：原版可运行时直接放行，否则申请仓库的查看区块并读取库存。
     * 返回 true 表示库存可读；false 表示仍在加载或已提示拒绝原因。
     */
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
                    + tickets.warehouses() + "/" + settings.limit() + "），请等待已有仓库释放");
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
            confirmReady(player, network);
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

    /** 推进正在加载的查看请求：查看区块就绪后读库存并确认会话，需要更多区块时留到下个 tick 继续。 */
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
                confirmReady(player, request.network());
            } catch (Loading ignored) {
                // 探测已经通过 tickets.include(...) 申请了下一批区块，下次 tick 再试。
            } catch (Refusal failure) {
                iterator.remove();
                leases.cancelUnconfirmed(player.getUUID(), now);
                player.displayClientMessage(wakeMessage(failure.getMessage()), true);
            }
        }
    }

    /** 标记远程会话已就绪；同一租约只提示一次“仓库已唤醒”。 */
    private static void confirmReady(ServerPlayer player, UUID network) {
        remoteSessions.put(player.getUUID(), network);
        if (leases.confirm(player.getUUID(), now))
            player.sendSystemMessage(wakeMessage("仓库已唤醒，可以查看库存"));
    }

    public static InventorySummary stock(ServerPlayer player, UUID network) {
        return stock(player, network, false);
    }

    public static InventorySummary accurateStock(ServerPlayer player, UUID network) {
        return stock(player, network, true);
    }

    /** 远程会话未就绪时返回空库存且不触发加载，避免打开界面就唤醒仓库。 */
    private static InventorySummary stock(ServerPlayer player, UUID network, boolean accurate) {
        if (!remoteReady(player, network)) return new InventorySummary();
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

    /** 校验并受理远程订单：先做整单库存与发货范围预检，实际打包等发货区域整片可运行后再进行。 */
    public static boolean order(ServerPlayer player, UUID network, PackageOrderWithCrafts order, String address) {
        UUID playerId = player.getUUID();
        LOGGER.info("Received remote dispatch request for logistics network {}", network);
        try {
            var access = access(player, network, true);
            Orders.recipient(access.level(), address);
            if (queuedOrders.containsKey(playerId)) throw new Refusal("上一笔订单正在准备发货，请稍候");
            var local = discover(access);
            local.prepare(order);
            tickets.dispatchArea(access.area());
            int id;
            do { id = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE); } while (!orderIds.add(id));
            queuedOrders.put(playerId, new QueuedOrder(id, network, order, address));
            leases.preparing(playerId, true);
            player.sendSystemMessage(wakeMessage("正在加载本单的完整发货区域"));
            return true;
        } catch (Loading e) {
            player.sendSystemMessage(wakeMessage("库存区块仍在加载，本单尚未受理，请稍后再下单"));
        } catch (Refusal failure) {
            player.sendSystemMessage(wakeMessage(failure.getMessage()));
        }
        return false;
    }

    /**
     * 推进等待发货区域的订单。库存或容器仍在变化导致的 Loading 只跳过本 tick，直到区域就绪或达到占用上限。
     * 订单交接完成后，对应的运行票据和订单号会在本次遍历末尾回收。
     */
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
                // 排队期间供货点或容器可能变化，重新探测即可；尚未扣除库存。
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
                player.sendSystemMessage(wakeMessage("发货区域准备失败，订单已取消"));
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

    /** 重新确认库存并把发货区域提升为实体刻票据；区域未就绪时返回 null。 */
    private static Orders prepareDispatch(Access access, QueuedOrder request) {
        Orders.recipient(access.level(), request.address());
        var local = discover(access);
        local.prepare(request.order());
        var chunks = tickets.dispatchArea(access.area());
        if (tickets.promote(access.area(), request.id(), chunks)
            || !tickets.dispatchReady(access.level(), chunks)) return null;
        local.checkExtractable();
        return local;
    }

    private static void cancelQueued(UUID player, QueuedOrder request) {
        tickets.demote(request.id());
        orderIds.remove(request.id());
        leases.preparing(player, false);
    }

    /** 由幻翼皮带钩子调用，记录本单包裹在皮带上的运输与最终交接进度。 */
    public static void courier(BeltBlockEntity belt, ItemStack carrier, boolean launched) {
        if (leases == null || leases.pending() == 0 || !(belt.getLevel() instanceof ServerLevel level)) return;
        if (!isWakingChunk(level.dimension(), belt.getBlockPos())) return;
        var box = MiniPhantomItem.copyCargoPackage(carrier);
        if (!PackageItem.hasOrderData(box)) return;
        int id = PackageItem.getOrderId(box);
        leases.observe(area -> area.dimension().equals(level.dimension()) && tickets.dispatchContains(id, belt.getBlockPos()),
            id, new Leases.Part(PackageItem.getLinkIndex(box), PackageItem.getIndex(box)), PackageItem.isFinal(box), launched, now);
    }

    /** 聊天栏的 /logisticswake wake 命令：只接受该玩家最近打开且仍有效的终端会话。 */
    static boolean wakeFromChat(ServerPlayer player, UUID session) {
        var menu = terminalOffers.get(player.getUUID());
        if (menu == null || !menu.sessionId.equals(session) || !menu.stillValid(player)
            || (player.containerMenu != menu && player.containerMenu != player.inventoryMenu)) {
            player.sendSystemMessage(wakeMessage("请重新打开要唤醒的频道"));
            return false;
        }
        open(player, menu.sessionNetwork);
        sendTerminalStatus(player, menu.sessionNetwork, usesNative(player, menu.sessionNetwork));
        return true;
    }

    static String statusLine() {
        return "唤醒仓库 " + tickets.warehouses() + " / " + settings.limit()
            + "，实际区块 " + tickets.chunks() + "，玩家 " + leases.players()
            + "，处理中订单 " + leases.pending() + "，输送中包裹 " + leases.onBelt()
            + "，处理中订单已交接包裹 " + leases.transferred();
    }

    static WakeSettings settings() {
        return settings;
    }
}
