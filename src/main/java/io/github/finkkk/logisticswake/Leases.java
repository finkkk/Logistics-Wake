package io.github.finkkk.logisticswake;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** All timestamps are server ticks. A ticket is shared, deadlines are personal. */
final class Leases<K> {
    enum Result { READY, LOADING, BUSY, LIMIT, COOLDOWN, MAX_HOLD }
    interface Tickets<K> {
        boolean acquire(K key);
        boolean ready(K key);
        void release(K key);
    }
    static final long IDLE = 600;
    private final Tickets<K> tickets;
    private final Map<UUID, Lease<K>> users = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<Integer, Shipment> orders = new HashMap<>();
    private final LongSupplier maxAge, cooldown;

    Leases(Tickets<K> tickets, LongSupplier maxAge, LongSupplier cooldown) {
        this.tickets = tickets;
        this.maxAge = maxAge;
        this.cooldown = cooldown;
    }

    private static final class Lease<K> {
        final K key;
        final long openedAt;
        long idleUntil;
        boolean ready, confirmed, leaving;
        final Set<Integer> pending = new HashSet<>();

        Lease(K key, long openedAt) {
            this.key = key;
            this.openedAt = openedAt;
        }
    }

    boolean holds(K key) {
        return holdsMatching(key::equals);
    }

    boolean holdsMatching(Predicate<K> predicate) {
        return users.values().stream().anyMatch(l -> predicate.test(l.key));
    }

    Result open(UUID id, K key, long now) {
        if (remaining(id, now) > 0) return Result.COOLDOWN;
        Lease<K> lease = users.get(id);
        if (lease == null) {
            if (!holds(key) && !tickets.acquire(key)) return Result.LIMIT;
            lease = new Lease<>(key, now);
            users.put(id, lease);
        }
        if (reachedMaxHold(id, now)) return Result.MAX_HOLD;
        if (!key.equals(lease.key) || lease.leaving || expired(lease, now)) return Result.BUSY;
        return checkReady(lease, now) ? Result.READY : Result.LOADING;
    }

    private boolean checkReady(Lease<K> lease, long now) {
        if (!tickets.ready(lease.key)) return false;
        if (!lease.ready) {
            lease.ready = true;
            lease.idleUntil = now + IDLE;
        }
        return true;
    }

    private boolean expired(Lease<K> lease, long now) {
        return now - lease.openedAt >= maxAge.getAsLong()
            || (lease.ready && lease.pending.isEmpty() && now >= lease.idleUntil);
    }

    boolean reachedMaxHold(UUID id, long now) {
        Lease<K> lease = users.get(id);
        return lease != null && now - lease.openedAt >= maxAge.getAsLong();
    }

    K heldBy(UUID id) {
        Lease<K> lease = users.get(id);
        return lease == null ? null : lease.key;
    }

    K active(UUID id, long now) {
        Lease<K> l = users.get(id);
        return l != null && !l.leaving && l.ready && !expired(l, now) && tickets.ready(l.key) ? l.key : null;
    }

    long remaining(UUID id, long now) {
        Long releasedAt = cooldowns.get(id);
        return releasedAt == null ? 0 : Math.max(0, cooldown.getAsLong() - (now - releasedAt));
    }

    boolean confirm(UUID id) {
        Lease<K> lease = users.get(id);
        if (lease.confirmed) return false;
        lease.confirmed = true;
        return true;
    }

    void rejectLayout(UUID id, K key, long now) {
        Lease<K> lease = users.get(id);
        if (lease != null && lease.key.equals(key) && lease.pending.isEmpty()) release(id, now);
    }

    void tick(long now, Predicate<UUID> online, Consumer<UUID> maxHoldReached) {
        cooldowns.entrySet().removeIf(entry -> remaining(entry.getKey(), now) == 0);
        for (UUID id : List.copyOf(users.keySet())) {
            Lease<K> l = users.get(id);
            if (!online.test(id)) l.leaving = true;
            if (expired(l, now) || (l.leaving && l.pending.isEmpty())) {
                boolean notify = !l.leaving && reachedMaxHold(id, now);
                release(id, now);
                if (notify) maxHoldReached.accept(id);
            } else if (!l.ready) checkReady(l, now);
        }
    }

    void logout(UUID id, long now) {
        Lease<K> l = users.get(id);
        if (l == null) return;
        l.leaving = true;
        if (l.pending.isEmpty()) release(id, now);
    }

    private void release(UUID id, long now) {
        Lease<K> lease = users.remove(id);
        lease.pending.forEach(orders::remove);
        if (!holds(lease.key)) tickets.release(lease.key);
        if (lease.confirmed && cooldown.getAsLong() > 0) cooldowns.put(id, now);
    }

    void stop() {
        for (UUID id : List.copyOf(users.keySet())) release(id, 0);
        cooldowns.clear();
    }

    long count() { return users.values().stream().map(l -> l.key).distinct().count(); }
    int players() { return users.size(); }
    int pending() { return orders.size(); }
    int onBelt() { return orders.values().stream().mapToInt(s -> s.belt.size()).sum(); }
    int transferred() { return orders.values().stream().mapToInt(s -> s.done.size()).sum(); }

    record Part(int link, int index) {}
    private static final class Shipment {
        final UUID owner;
        final int links;
        final Map<Integer, Integer> lengths = new HashMap<>();
        final Set<Part> belt = new HashSet<>(), done = new HashSet<>();

        Shipment(UUID owner, int links) {
            this.owner = owner;
            this.links = links;
        }
    }

    boolean known(int order) { return orders.containsKey(order); }

    void begin(UUID id, int order, int links) {
        if (known(order) || links < 1) throw new IllegalArgumentException();
        users.get(id).pending.add(order);
        orders.put(order, new Shipment(id, links));
    }

    // Packages can arrive out of order. A final fragment only closes its own link.
    void observe(Predicate<K> positionMatches, int order, Part part, boolean last, boolean launched, long now) {
        Shipment s = orders.get(order);
        if (s == null || part.link < 0 || part.link >= s.links || part.index < 0 || part.index >= 100) return;
        Lease<K> lease = users.get(s.owner);
        if (!positionMatches.test(lease.key) || s.done.contains(part)) return;
        if (!launched) {
            s.belt.add(part);
            return;
        }
        s.belt.remove(part);
        s.done.add(part);
        if (last) s.lengths.put(part.link, part.index + 1);
        if (s.lengths.size() != s.links) return;
        for (var e : s.lengths.entrySet())
            for (int i = 0; i < e.getValue(); i++)
                if (!s.done.contains(new Part(e.getKey(), i))) return;
        orders.remove(order);
        lease.pending.remove(order);
        if (lease.pending.isEmpty()) {
            if (lease.leaving) release(s.owner, now);
            else lease.idleUntil = now + IDLE;
        }
    }
}
