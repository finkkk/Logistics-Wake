package io.github.finkkk.logisticswake;

import io.github.finkkk.logisticswake.Warehouse.Area;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntSupplier;

final class WakeTickets implements Leases.Tickets<Area> {
    private static final TicketType<ChunkPos> TICKET =
        TicketType.create("logisticswake", Comparator.comparingLong(ChunkPos::toLong));

    private final MinecraftServer server;
    private final IntSupplier limit;
    private final Map<Area, Area> warehouses = new HashMap<>();
    private final Map<ResourceKey<Level>, Long2IntOpenHashMap> references = new HashMap<>();
    // A removed ticket may still affect chunk status until the next chunk tick.
    private final Map<ResourceKey<Level>, LongOpenHashSet> recentlyReleased = new HashMap<>();
    private int chunks;

    WakeTickets(MinecraftServer server, IntSupplier limit) {
        this.server = server;
        this.limit = limit;
    }

    int warehouses() { return warehouses.size(); }
    int chunks() { return chunks; }

    Area resolve(Area anchor, int side) {
        Area existing = warehouses.get(anchor);
        return existing == null ? anchor.withSide(side) : existing;
    }

    boolean holds(ResourceKey<Level> dimension, long chunk) {
        var refs = references.get(dimension);
        return refs != null && refs.containsKey(chunk);
    }

    boolean holdsIn(ResourceKey<Level> dimension) {
        return references.containsKey(dimension);
    }

    boolean affects(ResourceKey<Level> dimension, long chunk) {
        var released = recentlyReleased.get(dimension);
        return holds(dimension, chunk) || (released != null && released.contains(chunk));
    }

    void clearRecentlyReleased() {
        recentlyReleased.clear();
    }

    @Override public boolean acquire(Area area) {
        Area anchor = area.withSide(1);
        var level = server.getLevel(area.dimension());
        if (level == null || warehouses.containsKey(anchor) || warehouses() >= limit.getAsInt()) return false;
        warehouses.put(anchor, area);
        var refs = references.computeIfAbsent(area.dimension(), ignored -> new Long2IntOpenHashMap());
        var source = level.getChunkSource();
        area.chunks().forEach(pos -> {
            // Overlapping warehouses share the same level-32 ticket at each chunk.
            if (refs.addTo(pos.toLong(), 1) == 0) {
                source.addRegionTicket(TICKET, pos, 1, pos);
                chunks++;
            }
        });
        ((WarehouseTickerIndex) level).logisticswake$invalidateTickers();
        return true;
    }

    @Override public boolean ready(Area area) {
        var level = server.getLevel(area.dimension());
        return level != null && area.chunks().allMatch(chunk -> level.getChunkSource().isPositionTicking(chunk.toLong()));
    }

    @Override public void release(Area area) {
        warehouses.remove(area.withSide(1));
        var refs = references.get(area.dimension());
        var level = server.getLevel(area.dimension());
        area.chunks().forEach(pos -> {
            long key = pos.toLong();
            int count = refs.get(key);
            if (count > 1) refs.put(key, count - 1);
            else {
                refs.remove(key);
                chunks--;
                if (level != null) {
                    level.getChunkSource().removeRegionTicket(TICKET, pos, 1, pos);
                    recentlyReleased.computeIfAbsent(area.dimension(), ignored -> new LongOpenHashSet()).add(key);
                }
            }
        });
        if (refs.isEmpty()) references.remove(area.dimension());
        if (level != null) ((WarehouseTickerIndex) level).logisticswake$invalidateTickers();
    }
}
