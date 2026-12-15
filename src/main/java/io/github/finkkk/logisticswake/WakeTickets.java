package io.github.finkkk.logisticswake;

import io.github.finkkk.logisticswake.Warehouse.Area;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

import java.util.*;
import java.util.function.IntSupplier;

/**
 * 管理唤醒区块票据。仓库先持有查看票据（33 级，区块可读但不驱动 tick），
 * 发货时再为整片发货区域持有运行票据（31 级，方块和实体都 tick）。
 * 同一区块的票据按仓库和订单引用计数，最后一个持有者释放时才真正撤销。
 */
final class WakeTickets implements Leases.Tickets<Area> {
    // Region ticket 等级 = 33 - distance：0 为 Full（可读），2 为 Entity Ticking。
    private static final TicketType<ChunkPos> VIEW =
        TicketType.create("logisticswake_view", Comparator.comparingLong(ChunkPos::toLong));
    private static final TicketType<ChunkPos> RUN =
        TicketType.create("logisticswake_run", Comparator.comparingLong(ChunkPos::toLong));

    private static final int ENTITY_TICKING_DISTANCE = 2;

    private record Running(Area area, Set<ChunkPos> chunks) {}

    private final MinecraftServer server;
    private final IntSupplier limit, chunkLimit;
    private final Map<Area, Set<ChunkPos>> warehouses = new HashMap<>();
    private final Map<Integer, Running> shipments = new HashMap<>();
    private final Map<ResourceKey<Level>, Map<ChunkPos, Integer>> views = new HashMap<>();
    private final Map<ResourceKey<Level>, Map<ChunkPos, Integer>> running = new HashMap<>();
    // 刚撤销运行票据的区块多保留一 tick，避免 nativeAvailable 把票据惯性误判成原版自然加载。
    private final Map<ResourceKey<Level>, Set<ChunkPos>> recentlyRunning = new HashMap<>();

    WakeTickets(MinecraftServer server, IntSupplier limit, IntSupplier chunkLimit) {
        this.server = server;
        this.limit = limit;
        this.chunkLimit = chunkLimit;
    }

    int warehouses() { return warehouses.size(); }
    /** 查看票据覆盖的去重区块数。 */
    int chunks() { return views.values().stream().mapToInt(Map::size).sum(); }

    static boolean readable(ServerLevel level, ChunkPos chunk) {
        return level.getChunkSource().getChunkNow(chunk.x, chunk.z) != null;
    }

    boolean runsIn(ResourceKey<Level> dimension) {
        return running.containsKey(dimension);
    }

    boolean runs(ResourceKey<Level> dimension, ChunkPos chunk) {
        return running.getOrDefault(dimension, Map.of()).containsKey(chunk);
    }

    boolean affects(ResourceKey<Level> dimension, ChunkPos chunk) {
        return runs(dimension, chunk) || recentlyRunning.getOrDefault(dimension, Set.of()).contains(chunk);
    }

    void clearRecentlyReleased() {
        recentlyRunning.clear();
    }

    void checkLimit(Collection<ChunkPos> requested) {
        int allowed = chunkLimit.getAsInt();
        if (requested.size() > allowed) {
            throw new Warehouse.Refusal("仓库至少需要 " + requested.size() + " 个区块，当前上限为 "
                + allowed + "（maxWakeChunks）");
        }
    }

    @Override public boolean acquire(Area area) {
        if (server.getLevel(area.dimension()) == null || warehouses.containsKey(area)
            || warehouses() >= limit.getAsInt()) return false;
        warehouses.put(area, new HashSet<>());
        return true;
    }

    /** 把新发现的区块加入仓库的查看范围；先检查合并后的总数，超限时不会留下半套票据。 */
    void include(Area area, Collection<ChunkPos> chunks) {
        var held = warehouses.get(area);
        if (held == null) throw new Warehouse.Refusal("仓库已释放，请重新打开终端");
        var combined = new HashSet<>(held);
        combined.addAll(chunks);
        checkLimit(combined);
        for (ChunkPos chunk : chunks) {
            if (held.add(chunk)) add(views, area.dimension(), VIEW, 0, chunk);
        }
    }

    /**
     * 在区块上限内为已识别的仓库划出连续发货区域。区域优先扩成正方形；
     * 仓库本身狭长时按长边保留矩形，并以原范围为中心向两侧补齐。
     */
    Set<ChunkPos> dispatchArea(Area area) {
        var held = warehouses.get(area);
        if (held == null || held.isEmpty()) throw new Warehouse.Refusal("仓库尚未就绪，请重新唤醒");

        int minX = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        for (var chunk : held) {
            minX = Math.min(minX, chunk.x);
            minZ = Math.min(minZ, chunk.z);
            maxX = Math.max(maxX, chunk.x);
            maxZ = Math.max(maxZ, chunk.z);
        }
        int width = maxX - minX + 1;
        int depth = maxZ - minZ + 1;
        int allowed = chunkLimit.getAsInt();
        long required = (long) width * depth;
        if (required > allowed) {
            throw new Warehouse.Refusal("完整发货范围需要 " + required + " 个区块，当前上限为 "
                + allowed + "（maxWakeChunks），订单尚未打包");
        }

        // 先取能放下的最大正方形；某一轴本来就比正方形长时，保留长边并按另一轴补成矩形。
        int side = (int) Math.sqrt(allowed);
        int targetWidth = Math.max(width, Math.min(side, allowed / depth));
        int targetDepth = Math.max(depth, Math.min(side, allowed / targetWidth));
        minX -= (targetWidth - width) / 2;
        minZ -= (targetDepth - depth) / 2;
        return new HashSet<>(ChunkPos.rangeClosed(new ChunkPos(minX, minZ),
            new ChunkPos(minX + targetWidth - 1, minZ + targetDepth - 1)).toList());
    }

    @Override public boolean ready(Area area) {
        var held = warehouses.get(area);
        var level = server.getLevel(area.dimension());
        return held != null && !held.isEmpty() && level != null && held.stream().allMatch(chunk -> readable(level, chunk));
    }

    /** 为订单提升发货区域的运行票据；同一订单重复调用只增删发生变化的区块。 */
    boolean promote(Area area, int order, Set<ChunkPos> chunks) {
        checkLimit(chunks);
        var previous = shipments.get(order);
        var old = previous == null ? Set.<ChunkPos>of() : previous.chunks();
        if (old.equals(chunks)) return false;
        for (ChunkPos chunk : chunks) {
            if (!old.contains(chunk)) add(running, area.dimension(), RUN, ENTITY_TICKING_DISTANCE, chunk);
        }
        for (ChunkPos chunk : old) {
            if (!chunks.contains(chunk)) stopRunning(area, chunk);
        }
        shipments.put(order, new Running(area, Set.copyOf(chunks)));
        invalidateTickers(area.dimension());
        return true;
    }

    boolean dispatchReady(ServerLevel level, Set<ChunkPos> chunks) {
        return chunks.stream().allMatch(chunk -> level.getChunkSource().isPositionTicking(chunk.toLong())
            && level.isPositionEntityTicking(chunk.getMiddleBlockPosition(64)));
    }

    boolean dispatchContains(int order, BlockPos pos) {
        var shipment = shipments.get(order);
        return shipment != null && shipment.chunks().contains(new ChunkPos(pos));
    }

    void demote(int order) {
        var shipment = shipments.remove(order);
        if (shipment == null) return;
        shipment.chunks().forEach(chunk -> stopRunning(shipment.area(), chunk));
        invalidateTickers(shipment.area().dimension());
    }

    /** 释放仓库的查看票据，同时撤销仍挂在该仓库名下的订单运行票据。 */
    @Override public void release(Area area) {
        for (int id : List.copyOf(shipments.keySet())) {
            if (shipments.get(id).area().equals(area)) demote(id);
        }
        var held = warehouses.remove(area);
        held.forEach(chunk -> remove(views, area.dimension(), VIEW, 0, chunk));
    }

    // 同一区块会被多个仓库或订单共用：计数从 0 变 1 才加票据，从 1 变 0 才撤票据。
    private void add(Map<ResourceKey<Level>, Map<ChunkPos, Integer>> index, ResourceKey<Level> dimension,
                     TicketType<ChunkPos> type, int distance, ChunkPos chunk) {
        var counts = index.computeIfAbsent(dimension, ignored -> new HashMap<>());
        if (counts.merge(chunk, 1, Integer::sum) == 1) {
            server.getLevel(dimension).getChunkSource().addRegionTicket(type, chunk, distance, chunk);
        }
    }

    private boolean remove(Map<ResourceKey<Level>, Map<ChunkPos, Integer>> index, ResourceKey<Level> dimension,
                           TicketType<ChunkPos> type, int distance, ChunkPos chunk) {
        var counts = index.get(dimension);
        int remaining = counts.get(chunk) - 1;
        if (remaining > 0) {
            counts.put(chunk, remaining);
            return false;
        }
        counts.remove(chunk);
        if (counts.isEmpty()) index.remove(dimension);
        var level = server.getLevel(dimension);
        if (level != null) level.getChunkSource().removeRegionTicket(type, chunk, distance, chunk);
        return true;
    }

    private void stopRunning(Area area, ChunkPos chunk) {
        if (remove(running, area.dimension(), RUN, ENTITY_TICKING_DISTANCE, chunk)) {
            recentlyRunning.computeIfAbsent(area.dimension(), ignored -> new HashSet<>()).add(chunk);
        }
    }

    private void invalidateTickers(ResourceKey<Level> dimension) {
        if (server.getLevel(dimension) instanceof WarehouseTickerIndex index) index.logisticswake$invalidateTickers();
    }
}
