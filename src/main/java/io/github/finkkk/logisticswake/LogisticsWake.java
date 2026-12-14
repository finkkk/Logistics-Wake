package io.github.finkkk.logisticswake;

import com.simibubi.create.Create;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.logistics.box.PackageItem;
import com.simibubi.create.content.logistics.packager.InventorySummary;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.mojang.brigadier.arguments.IntegerArgumentType;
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
import java.util.function.IntSupplier;
import static io.github.finkkk.logisticswake.Warehouse.*;
import static net.minecraft.commands.Commands.literal;
import static net.minecraft.commands.Commands.argument;

@Mod("logisticswake")
public final class LogisticsWake {
    private static final TicketType<ChunkPos> TICKET = TicketType.create("logisticswake", Comparator.comparingLong(ChunkPos::toLong));
    // Ticket level changes can remain queued until the next chunk tick.
    private static final Set<WarehouseChunk> recentlyReleased = new HashSet<>();
    private static Settings settings;
    private static Tickets tickets;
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
            tickets = new Tickets(server, settings.limit()::get);
            leases = new Leases<>(tickets, () -> settings.hold().get() * 20L, () -> settings.cooldown().get() * 20L);
        });
        bus.addListener((ServerTickEvent.Post e) -> {
            recentlyReleased.clear();
            if (leases == null) return;
            var players = e.getServer().getPlayerList();
            leases.tick(++now, id -> players.getPlayer(id) != null, id -> {
                var player = players.getPlayer(id);
                if (player == null) return;
                String message = maxHoldMessage() + "，已释放本次唤醒额度";
                if (leases.remaining(id, now) > 0) message += "。" + cooling(player);
                player.sendSystemMessage(wakeMessage(message));
            });
        });
        bus.addListener((PlayerEvent.PlayerLoggedOutEvent e) -> {
            if (leases != null && e.getEntity() instanceof ServerPlayer player) leases.logout(player.getUUID(), now);
        });
        bus.addListener((ServerStoppingEvent e) -> {
            if (leases != null) leases.stop();
            leases = null;
            tickets = null;
            recentlyReleased.clear();
        });
    }

    private record Setting(String key, int min, int max, ModConfigSpec.IntValue value) {
        static Setting define(ModConfigSpec.Builder builder, String key, int initial, int min, int max) {
            return new Setting(key, min, max, builder.defineInRange(key, initial, min, max));
        }
        int get() { return value.get(); }
    }

    private record Settings(Setting cooldown, Setting hold, Setting limit, Setting range, ModConfigSpec spec) {
        static Settings create() {
            var builder = new ModConfigSpec.Builder();
            var cooldown = Setting.define(builder, "cooldownSeconds", 60, 0, 86400);
            var hold = Setting.define(builder, "maxHoldSeconds", 300, 1, 86400);
            var limit = Setting.define(builder, "maxChunks", 16, 1, 1024);
            var range = Setting.define(builder, "wakeChunkSide", 1, 1, 32);
            return new Settings(cooldown, hold, limit, range, builder.build());
        }
        List<Setting> entries() { return List.of(cooldown, hold, limit, range); }
    }

    private record WarehouseChunk(ResourceKey<Level> dimension, ChunkPos chunk) {}

    static final class Tickets implements Leases.Tickets<Area> {
        private final MinecraftServer server;
        private final IntSupplier limit;
        private final Map<WarehouseChunk, Integer> references = new HashMap<>();

        Tickets(MinecraftServer server, IntSupplier limit) {
            this.server = server;
            this.limit = limit;
        }

        int count() { return references.size(); }
        boolean holds(WarehouseChunk chunk) { return references.containsKey(chunk); }

        @Override public boolean acquire(Area area) {
            var level = server.getLevel(area.dimension());
            if (level == null) return false;
            var chunks = area.chunks().map(chunk -> new WarehouseChunk(area.dimension(), chunk)).toList();
            long additional = chunks.stream().filter(chunk -> !holds(chunk)).count();
            if (additional > 0 && count() + additional > limit.getAsInt()) return false;
            for (WarehouseChunk chunk : chunks) {
                // Distance 1 from FULL (33) gives each selected chunk a level-32 ticket.
                if (references.merge(chunk, 1, Integer::sum) == 1)
                    level.getChunkSource().addRegionTicket(TICKET, chunk.chunk(), 1, chunk.chunk());
            }
            return true;
        }

        @Override public boolean ready(Area area) {
            var level = server.getLevel(area.dimension());
            return level != null && area.chunks().allMatch(chunk -> level.getChunkSource().isPositionTicking(chunk.toLong()));
        }

        @Override public void release(Area area) {
            var level = server.getLevel(area.dimension());
            area.chunks().forEach(pos -> {
                var chunk = new WarehouseChunk(area.dimension(), pos);
                int remaining = references.get(chunk) - 1;
                if (remaining > 0) references.put(chunk, remaining);
                else {
                    references.remove(chunk);
                    if (level != null) {
                        level.getChunkSource().removeRegionTicket(TICKET, pos, 1, pos);
                        recentlyReleased.add(chunk);
                    }
                }
            });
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
            var chunk = new WarehouseChunk(area.dimension(), area.chunk());
            boolean wakeTicket = tickets != null && (tickets.holds(chunk) || recentlyReleased.contains(chunk));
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
        return tickets != null && tickets.holds(new WarehouseChunk(dimension, new ChunkPos(position)));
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

    public static boolean open(ServerPlayer player, UUID network) {
        if (usesNative(player, network)) return true;
        try {
            checkAccess(player, network);
            if (leases.remaining(player.getUUID(), now) > 0) throw new Refusal(cooling(player));
            var links = links(network);
            var anchor = singleArea(links);
            var held = leases.heldBy(player.getUUID());
            var area = held != null && anchor.equals(held.withSide(1)) ? held : anchor.withSide(settings.range().get());
            var level = warehouseLevel(player, area);
            boolean needsFirstTick = ((WarehouseTickAccess) level).logisticswake$isDimensionIdle() && !leases.holds(area);
            switch (leases.open(player.getUUID(), area, now)) {
                case READY -> {
                    if (needsFirstTick) throw new Refusal("正在唤醒仓库，请稍后再次右键");
                    try {
                        inspectRoutes(level, area, links, network, null);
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
                case LIMIT -> throw new Refusal("无法唤醒 " + area.side() + "×" + area.side()
                    + " 的仓库，所需区块将超出全服上限（" + tickets.count() + "/" + settings.limit().get() + "）");
                case COOLDOWN -> throw new Refusal(cooling(player));
                case MAX_HOLD -> throw new Refusal(maxHoldMessage());
            }
        } catch (Refusal failure) {
            player.displayClientMessage(wakeMessage(failure.getMessage()), true);
        }
        return false;
    }

    private static Orders access(ServerPlayer player, UUID network, String address) {
        checkAccess(player, network);
        if (leases.remaining(player.getUUID(), now) > 0) throw new Refusal(cooling(player));
        if (leases.reachedMaxHold(player.getUUID(), now)) throw new Refusal(maxHoldMessage());
        var links = links(network);
        var anchor = singleArea(links);
        var area = leases.active(player.getUUID(), now);
        if (area == null || !anchor.equals(area.withSide(1))) throw new Refusal("仓库已释放，请重新打开终端");
        var level = warehouseLevel(player, area);
        return new Orders(level, inspectRoutes(level, area, links, network, address));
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
        var chunk = new ChunkPos(belt.getBlockPos());
        leases.observe(area -> area.dimension().equals(level.dimension()) && area.contains(chunk),
            PackageItem.getOrderId(box), new Leases.Part(PackageItem.getLinkIndex(box),
            PackageItem.getIndex(box)), PackageItem.isFinal(box), launched, now);
    }

    private static void commands(RegisterCommandsEvent event) {
        var root = literal("logisticswake").requires(s -> s.hasPermission(2));
        root.then(literal("status").executes(ctx -> {
            ctx.getSource().sendSuccess(() -> Component.literal("唤醒区块 " + tickets.count() + "，玩家 " + leases.players()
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
                String timing = option == settings.range() ? "，从下一次新唤醒开始使用" : "，已即时应用";
                ctx.getSource().sendSuccess(() -> wakeMessage(option.key() + " = " + value + timing), true);
                return 1;
            })));
        }
        root.then(config);
        event.getDispatcher().register(root);
    }
}
