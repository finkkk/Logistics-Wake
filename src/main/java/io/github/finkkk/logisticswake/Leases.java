package io.github.finkkk.logisticswake;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * 唤醒额度的账本。仓库票据可由多个玩家共用，但计时和冷却按玩家分别计算。
 * 所有时间都是服务器 tick，并由 {@link #tick} 驱动过期与释放。
 */
final class Leases<K> {
    enum Result { READY, LOADING, BUSY, LIMIT, COOLDOWN, MAX_HOLD }
    interface Tickets<K> {
        boolean acquire(K key);
        boolean ready(K key);
        void release(K key);
    }
    private final Tickets<K> tickets;
    private final Map<UUID, Lease<K>> users = new HashMap<>();
    private final Map<K, SharedArea> areas = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new HashMap<>();
    private final Map<Integer, Shipment> orders = new HashMap<>();
    private final LongSupplier maxAge, cooldown, idle;

    Leases(Tickets<K> tickets, LongSupplier maxAge, LongSupplier cooldown, LongSupplier idle) {
        this.tickets = tickets;
        this.maxAge = maxAge;
        this.cooldown = cooldown;
        this.idle = idle;
    }

    private static final class Lease<K> {
        final K key;
        final long openedAt;
        long idleSince;
        boolean ready, confirmed, leaving, preparing;
        final Set<Integer> pending = new HashSet<>();

        Lease(K key, long openedAt) {
            this.key = key;
            this.openedAt = openedAt;
        }
    }

    private static final class SharedArea {
        int users;
        boolean ready;
        long lastCheck = Long.MIN_VALUE;
    }

    Result open(UUID id, K key, long now) {
        // 已有记录的玩家不会重复占名额；共享仓库从第二名玩家起复用同一个区域。
        if (remaining(id, now) > 0) return Result.COOLDOWN;
        Lease<K> lease = users.get(id);
        if (lease == null) {
            SharedArea shared = areas.get(key);
            if (shared == null) {
                if (!tickets.acquire(key)) return Result.LIMIT;
                shared = new SharedArea();
                areas.put(key, shared);
            }
            shared.users++;
            lease = new Lease<>(key, now);
            users.put(id, lease);
        }
        if (now - lease.openedAt >= maxAge.getAsLong()) return Result.MAX_HOLD;
        if (!key.equals(lease.key) || lease.leaving || idleExpired(lease, now)) return Result.BUSY;
        return checkReady(lease, now) ? Result.READY : Result.LOADING;
    }

    private boolean checkReady(Lease<K> lease, long now) {
        if (lease.ready) return true;
        SharedArea shared = areas.get(lease.key);
        // 同一共享区域每个 tick 只真正查询一次票据是否就绪，多个玩家复用结果。
        if (!shared.ready && shared.lastCheck != now) {
            shared.lastCheck = now;
            shared.ready = tickets.ready(lease.key);
        }
        if (!shared.ready) return false;
        lease.ready = true;
        lease.idleSince = now;
        return true;
    }

    private boolean idleExpired(Lease<K> lease, long now) {
        // 正在准备订单或还有未交接包裹时，即使长时间没操作也不算空闲。
        return lease.ready && !lease.preparing && lease.pending.isEmpty() && now - lease.idleSince >= idle.getAsLong();
    }

    boolean reachedMaxHold(UUID id, long now) {
        Lease<K> lease = users.get(id);
        return lease != null && now - lease.openedAt >= maxAge.getAsLong();
    }

    K active(UUID id, long now) {
        Lease<K> l = users.get(id);
        return l != null && !l.leaving && l.ready && now - l.openedAt < maxAge.getAsLong()
            && !idleExpired(l, now) ? l.key : null;
    }

    K current(UUID id, long now) {
        Lease<K> lease = users.get(id);
        return lease != null && !lease.leaving && !reachedMaxHold(id, now) && !idleExpired(lease, now) ? lease.key : null;
    }

    long remaining(UUID id, long now) {
        Long releasedAt = cooldowns.get(id);
        return releasedAt == null ? 0 : Math.max(0, cooldown.getAsLong() - (now - releasedAt));
    }

    boolean confirm(UUID id, long now) {
        Lease<K> lease = users.get(id);
        if (lease.confirmed) return false;
        lease.confirmed = true;
        lease.idleSince = now;
        return true;
    }

    void cancelUnconfirmed(UUID id, long now) {
        Lease<K> lease = users.get(id);
        if (lease != null && !lease.confirmed) release(id, now);
    }

    /** 释放到期、空闲或离线后已无在途包裹的个人额度；共享区域的最后一名使用者离开时才撤销票据。 */
    void tick(long now, Predicate<UUID> online, Consumer<UUID> maxHoldReached) {
        long cooldownTicks = cooldown.getAsLong();
        long maxAgeTicks = maxAge.getAsLong();
        cooldowns.values().removeIf(releasedAt -> now - releasedAt >= cooldownTicks);
        var iterator = users.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            UUID id = entry.getKey();
            Lease<K> l = entry.getValue();
            if (!online.test(id)) l.leaving = true;
            boolean timedOut = now - l.openedAt >= maxAgeTicks;
            if (timedOut || idleExpired(l, now) || (l.leaving && l.pending.isEmpty())) {
                iterator.remove();
                release(id, l, now);
                if (timedOut && !l.leaving) maxHoldReached.accept(id);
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
        release(id, lease, now);
    }

    private void release(UUID id, Lease<K> lease, long now) {
        lease.pending.forEach(orders::remove);
        if (--areas.get(lease.key).users == 0) {
            areas.remove(lease.key);
            tickets.release(lease.key);
        }
        if (lease.confirmed && cooldown.getAsLong() > 0) cooldowns.put(id, now);
    }

    void stop() {
        for (UUID id : List.copyOf(users.keySet())) release(id, 0);
        cooldowns.clear();
    }

    int count() { return areas.size(); }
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

    void preparing(UUID id, boolean preparing) {
        var lease = users.get(id);
        if (lease != null) lease.preparing = preparing;
    }

    void begin(UUID id, int order, int links) {
        if (known(order) || links < 1) throw new IllegalArgumentException();
        var lease = users.get(id);
        lease.preparing = false;
        lease.pending.add(order);
        orders.put(order, new Shipment(id, links));
    }

    // 包裹可能乱序到达；每条链接以带 last 标记的包裹收尾，全部链接的包裹都交接后才结束订单。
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
            else lease.idleSince = now;
        }
    }
}
