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

final class WakeTickets implements Leases.Tickets<Area> {
    private static final TicketType<ChunkPos> VIEW =
        TicketType.create("logisticswake_view", Comparator.comparingLong(ChunkPos::toLong));
    private static final TicketType<ChunkPos> RUN =
        TicketType.create("logisticswake_run", Comparator.comparingLong(ChunkPos::toLong));

    private record Running(Area area, Set<ChunkPos> chunks, Set<BlockPos> dropFunnels) {}

    private final MinecraftServer server;
    private final IntSupplier limit, chunkLimit;
    private final Map<Area, Set<ChunkPos>> warehouses = new HashMap<>();
    private final Map<Integer, Running> shipments = new HashMap<>();
    private final Map<ResourceKey<Level>, Map<ChunkPos, Integer>> views = new HashMap<>();
    private final Map<ResourceKey<Level>, Map<ChunkPos, Integer>> running = new HashMap<>();
    private final Map<ResourceKey<Level>, Set<ChunkPos>> recentlyRunning = new HashMap<>();

    WakeTickets(MinecraftServer server, IntSupplier limit, IntSupplier chunkLimit) {
        this.server = server;
        this.limit = limit;
        this.chunkLimit = chunkLimit;
    }

    int warehouses() { return warehouses.size(); }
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

    @Override public boolean ready(Area area) {
        var held = warehouses.get(area);
        var level = server.getLevel(area.dimension());
        return held != null && !held.isEmpty() && level != null && held.stream().allMatch(chunk -> readable(level, chunk));
    }

    boolean promote(Area area, int order, Set<ChunkPos> chunks) {
        return promote(area, order, chunks, Set.of());
    }

    boolean promote(Area area, int order, Set<ChunkPos> chunks, Set<BlockPos> dropFunnels) {
        include(area, chunks);
        var previous = shipments.get(order);
        var old = previous == null ? Set.<ChunkPos>of() : previous.chunks();
        if (old.equals(chunks)) {
            if (previous != null && !previous.dropFunnels().equals(dropFunnels))
                shipments.put(order, new Running(area, old, Set.copyOf(dropFunnels)));
            return false;
        }
        for (ChunkPos chunk : chunks) {
            if (!old.contains(chunk)) add(running, area.dimension(), RUN, 1, chunk);
        }
        for (ChunkPos chunk : old) {
            if (!chunks.contains(chunk)) stopRunning(area, chunk);
        }
        shipments.put(order, new Running(area, Set.copyOf(chunks), Set.copyOf(dropFunnels)));
        invalidateTickers(area.dimension());
        return true;
    }

    Set<BlockPos> dropFunnels(ResourceKey<Level> dimension) {
        var funnels = new HashSet<BlockPos>();
        for (var shipment : shipments.values()) {
            if (shipment.area().dimension().equals(dimension)) funnels.addAll(shipment.dropFunnels());
        }
        return funnels;
    }

    boolean dispatchReady(ServerLevel level, Set<ChunkPos> chunks) {
        return chunks.stream().allMatch(chunk -> level.getChunkSource().isPositionTicking(chunk.toLong()));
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

    @Override public void release(Area area) {
        for (int id : List.copyOf(shipments.keySet())) {
            if (shipments.get(id).area().equals(area)) demote(id);
        }
        var held = warehouses.remove(area);
        held.forEach(chunk -> remove(views, area.dimension(), VIEW, 0, chunk));
    }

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
        if (remove(running, area.dimension(), RUN, 1, chunk)) {
            recentlyRunning.computeIfAbsent(area.dimension(), ignored -> new HashSet<>()).add(chunk);
        }
    }

    private void invalidateTickers(ResourceKey<Level> dimension) {
        if (server.getLevel(dimension) instanceof WarehouseTickerIndex index) index.logisticswake$invalidateTickers();
    }
}
